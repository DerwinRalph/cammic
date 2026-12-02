"""Tests the receiver's video with a fake phone: real pairing keys, encryption, TCP and H.264/HEVC.

Usage: python test_video.py PATH_TO_FFMPEG        (no phone or installed webcam needed)
"""
import base64
import hmac
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time

import numpy as np

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import network_mic as nm
import secure as S
import video

FFMPEG = sys.argv[1]
nm.save_config = lambda cfg: None
nm.PORT = 50991
KEY = os.urandom(32)
results = []


def check(name, ok, note=""):
    results.append(bool(ok))
    print("PASS" if ok else "FAIL", name, note, flush=True)


def until(fn, seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if fn():
            return True
        time.sleep(0.05)
    return False


def encode(codec, w, h, fps, seconds):
    """Access units of a picture with a red, green, blue and white corner: [(key, bytes)]."""
    src = (f"color=red:s={w//2}x{h//2}:r={fps}[a];color=lime:s={w//2}x{h//2}:r={fps}[b];"
           f"color=blue:s={w//2}x{h//2}:r={fps}[c];color=white:s={w//2}x{h//2}:r={fps}[d];"
           "[a][b]hstack[t];[c][d]hstack[u];[t][u]vstack,"
           "scale=out_color_matrix=bt709:out_range=limited,format=yuv420p")
    if codec == "h264":
        enc = ["-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-x264-params", f"keyint={fps*2}:scenecut=0:sliced-threads=0"]
    else:
        enc = ["-c:v", "libx265", "-preset", "ultrafast", "-tune", "zerolatency", "-x265-params", f"keyint={fps*2}:scenecut=0:log-level=none:repeat-headers=1"]
    path = os.path.join(os.environ["TEMP"], f"cammic_test.{codec}")
    subprocess.run([FFMPEG, "-v", "error", "-y", "-filter_complex", src, "-t", str(seconds), *enc, "-f", codec, path], check=True)
    import av
    out = []
    with av.open(path, format=codec) as f:
        for p in f.demux(video=0):
            if p.size:
                out.append((p.is_keyframe, bytes(p)))
    os.remove(path)
    return out


class FakePhone:
    """The phone's half of a session, enough to serve video."""

    def __init__(self):
        self.server = socket.create_server(("127.0.0.1", nm.PORT))
        self.session, self.got = None, []
        self.accepted = 0
        threading.Thread(target=self._discovery, daemon=True).start()
        threading.Thread(target=self._serve, daemon=True).start()

    def _discovery(self):
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        u.bind(("127.0.0.1", nm.PORT))
        while True:
            try:
                d, a = u.recvfrom(500)
            except OSError:
                continue
            if d == b"NMIC2 FIND":
                u.sendto(b"NMIC2 HERE fake1 Fake Phone", a)

    def _serve(self):
        while True:
            s, _ = self.server.accept()
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            (n,) = struct.unpack(">I", S.read_exact(s, 4))
            body = S.read_exact(s, n)
            fields, i = [], 1
            while i < n:
                (k,) = struct.unpack_from(">H", body, i)
                fields.append(body[i + 2:i + 2 + k])
                i += 2 + k
            pc, na, pka = fields
            key, nb = S.new_key(), os.urandom(32)
            pkb = S.public_bytes(key)
            tr = S.pack(S.LABEL, pc, na, pka, nb, pkb)
            S.send_msg(s, S.HELLO_OK, nb, pkb, S.mac(KEY, b"phone", tr))
            (proof,) = S.recv_msg(s, S.FINISH, 1)
            assert hmac.compare_digest(proof, S.mac(KEY, b"pc", tr))
            k = S.hkdf(S.shared(key, pka), KEY, b"session" + tr, 128)
            session = S.Session(s, send=k[32:64], recv=k[0:32], udp_send=k[96:128], udp_recv=k[64:96])
            self.session, self.accepted = session, self.accepted + 1
            threading.Thread(target=self._read, args=(session,), daemon=True).start()

    def _read(self, session):
        try:
            while True:
                m = json.loads(session.recv()[1:])
                self.got.append(m["t"])
                if m["t"] == "ping":
                    self.send({"t": "pong", "c": m["c"], "p": time.perf_counter_ns() // 1000 + 777_000_000}, session)
        except (OSError, S.SecureError):
            pass

    def send(self, message, session=None):
        (session or self.session).send(b"\0" + json.dumps(message).encode())

    def info(self, **kw):
        self.send({"t": "info", "mic": False, "cam": True, "rot": 0, "mirror": False, "codec": "h264", **kw})

    def play(self, units, fps, hevc=False, seconds=None):
        due = time.perf_counter()
        end = due + (seconds or len(units) / fps)
        i = 0
        while time.perf_counter() < end:
            key, data = units[i % len(units)]
            i += 1
            pts = time.perf_counter_ns() // 1000 + 777_000_000
            self.session.send(struct.pack(">BBQ", 2, key | (2 if hevc else 0), pts) + data)
            due += 1 / fps
            time.sleep(max(0, due - time.perf_counter()))


class Sink:
    """Stands in for the webcam."""
    started = in_use = False
    error = ""

    def __init__(self):
        self.frame, self.count = None, 0

    def write(self, nv12):
        self.frame, self.count = nv12.copy(), self.count + 1

    def stop(self):
        pass


NAMES = {"R": (63, 102, 240), "G": (173, 42, 26), "B": (32, 240, 118), "W": (235, 128, 128)}


def corners(frame, inset=0.25, x0=0, x1=video.W):
    """Names of the colours at the four quarters: top-left, top-right, bottom-left, bottom-right."""
    out = ""
    for fy in (inset, 1 - inset):
        for fx in (inset, 1 - inset):
            x, y = int(x0 + (x1 - x0) * fx), int(video.H * fy)
            px = (int(frame[y, x]), int(frame[video.H + y // 2, x // 2 * 2]), int(frame[video.H + y // 2, x // 2 * 2 + 1]))
            out += next((n for n, c in NAMES.items() if all(abs(a - b) < 14 for a, b in zip(px, c))), "?")
    return out


phone = FakePhone()
rx = nm.Receiver({"pc_id": "pcvideo1", "device": "", "buffer_ms": 40, "sync_ms": 0, "webcam": False, "phone_ip": "127.0.0.1",
                  "phones": {"fake1": {"name": "Fake", "key": base64.b64encode(KEY).decode()}}})
sink = Sink()
rx.camera = rx.video.camera = sink
rx.start()
check("placeholder before any phone", until(lambda: sink.frame is not None, 3) and sink.frame[:video.H].max() > 100)
check("connects", until(lambda: phone.session and rx.connected, 8), rx.status())

h264 = encode("h264", 1920, 1080, 30, 2)
phone.info()
phone.play(h264, 30, seconds=4)
check("1080p30 H.264: every frame", rx.video.decoded >= 115, f"{rx.video.decoded} of 120, errors {rx.video.errors}")
check("picture is right", corners(sink.frame) == "RGBW", corners(sink.frame))
check("stats", abs(rx.video.fps - 30) < 4 and rx.video.mbps > 0, f"{rx.video.fps:.0f} fps")
check("delay is measured and small", rx.video.delay_ms is not None and 0 <= rx.video.delay_ms < 60, f"{rx.video.delay_ms} ms")
check("preview picture", until(lambda: rx.video.take_preview() is not None, 2))

for turn, mirror, want in ((180, False, "WBGR"), (0, True, "GRWB")):
    phone.info(rot=turn, mirror=mirror)
    phone.play(h264, 30, seconds=0.7)
    check(f"turn {turn} mirror {mirror}", corners(sink.frame) == want, corners(sink.frame))
for turn, want in ((90, "BRWG"), (270, "GWRB")):
    phone.info(rot=turn)
    phone.play(h264, 30, seconds=0.7)
    width = 1080 * 1080 // 1920
    left = (video.W - width) // 2
    got = corners(sink.frame, x0=left, x1=left + width)
    bars = int(sink.frame[540, 100]) == 16 and int(sink.frame[540, 1820]) == 16
    check(f"portrait {turn}: upright with black bars", got == want and bars, got)

phone.info()
h264_60 = encode("h264", 1920, 1080, 60, 2)
before, skips = rx.video.decoded, rx.video.skipped
phone.play(h264_60, 60, seconds=4)
time.sleep(0.2)
n = rx.video.decoded - before
check("1080p60 keeps up", n >= 232 and rx.video.skipped == skips, f"{n} of 240, delay {rx.video.delay_ms} ms")

phone.info(rot=90)
before = rx.video.decoded
phone.play(h264_60, 60, seconds=3)
n = rx.video.decoded - before
check("1080p60 turned keeps up", n >= 172, f"{n} of 180, delay {rx.video.delay_ms} ms")

phone.info(codec="hevc")
hevc = encode("hevc", 1920, 1080, 30, 2)
phone.play(hevc, 30, hevc=True, seconds=2)
check("switches to HEVC", corners(sink.frame) == "RGBW", corners(sink.frame))
small = encode("h264", 1280, 720, 30, 2)
phone.info()
phone.play(small, 30, seconds=2)
check("switches to 720p H.264, scaled up", corners(sink.frame) == "RGBW" and rx.video.size == (1280, 720), rx.video.size)

# damage
errors = rx.video.errors
phone.session.send(struct.pack(">BBQ", 2, 1, 1) + os.urandom(20000))
phone.session.send(b"\2\1")
phone.session.send(b"\0[1,2]")
phone.session.send(b"\7junk")
phone.got.clear()
phone.play(small, 30, seconds=2.5)
check("recovers from damaged video", rx.connected and rx.video.active and corners(sink.frame) == "RGBW", corners(sink.frame))

# starting in the middle of a stream must not show garbage
rx.video.reset()
seen = rx.video.decoded
phone.play([u for u in small if not u[0]], 30, seconds=0.5)
check("waits for a key frame", rx.video.decoded == seen)
phone.play(small, 30, seconds=1)
check("then continues", rx.video.decoded > seen)

# dropped connection
was = phone.accepted
phone.session.close()
check("placeholder after the connection drops", until(lambda: not rx.video.active and sink.frame[:video.H].max() < 170, 4))
check("reconnects", until(lambda: phone.accepted > was and rx.connected, 8))
phone.info()
phone.play(small, 30, seconds=1.5)
check("video resumes", rx.video.active and corners(sink.frame) == "RGBW")

# a phone that goes silent (out of range) without closing
was = phone.accepted
phone.send = lambda *a, **k: None
check("silent phone is noticed", until(lambda: not rx.connected, 9))
rx.stop()
print(f"{sum(results)}/{len(results)} passed")
sys.exit(not all(results))
