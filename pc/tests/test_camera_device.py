"""End-to-end camera test against the real app on an emulator or a phone connected over adb.

The app must be running and started, with permissions granted, and (emulator) the port forwarded.
Usage: python test_camera_device.py ADB SERIAL IP SNAPSHOT_FOLDER [--webcam]
It taps buttons in the app and saves one picture per lens. --webcam also feeds the real webcam.
"""
import os
import re
import subprocess
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import network_mic as nm
import secure
import video
from PIL import Image

ADB, SERIAL, IP, OUT = sys.argv[1:5]
APP = "com.cammic.app"
nm.save_config = lambda cfg: None
results = []


def adb(*args):
    return subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=60).stdout


def screen():
    adb("shell", "uiautomator dump /sdcard/cammic.xml")
    return adb("shell", "cat /sdcard/cammic.xml")


def find(text, xml):
    m = re.search(r'text="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % re.escape(text), xml)
    return tuple(map(int, m.groups())) if m else None


def size():
    return tuple(map(int, re.findall(r"(\d+)x(\d+)", adb("shell", "wm size"))[-1]))


SW, SH = size()


def swipe(down):
    a, b = int(SH * 0.75), int(SH * 0.35)
    if not down:
        a, b = b, a
    # near the edge, away from sliders and the preview
    adb("shell", f"input swipe {int(SW * 0.06)} {a} {int(SW * 0.06)} {b} 500")
    time.sleep(0.6)


def tap(text, tries=8):
    """Finds a button, scrolling down and then up."""
    if text.startswith("Use "):               # the switches are at the top, next to Start/Stop
        for _ in range(5):
            swipe(down=False)
    for i in range(tries * 2):
        box = find(text, screen())
        if box and SH * 0.06 < (box[1] + box[3]) / 2 < SH * 0.94:
            adb("shell", f"input tap {(box[0] + box[2]) // 2} {(box[1] + box[3]) // 2}")
            return True
        swipe(down=i < tries)
    return False


def check(name, ok, note=""):
    results.append(bool(ok))
    print("PASS" if ok else "FAIL", name, note, flush=True)


def until(fn, seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if fn():
            return True
        time.sleep(0.2)
    return False


class Sink:
    started = in_use = False
    error = ""

    def __init__(self):
        self.frame, self.count = None, 0

    def write(self, nv12):
        self.frame, self.count = nv12.copy(), self.count + 1

    def stop(self):
        pass


def snapshot(name):
    ppm = video.to_ppm(sink.frame)
    head = b"P6 %d %d 255 " % (video.PREVIEW_W, video.PREVIEW_H)
    Image.frombytes("RGB", (video.PREVIEW_W, video.PREVIEW_H), ppm[len(head):]).save(os.path.join(OUT, name + ".png"))


def measure(seconds=4):
    time.sleep(1.5)
    n, b, t = rx.video.decoded, rx.video.errors, time.monotonic()
    time.sleep(seconds)
    return (rx.video.decoded - n) / (time.monotonic() - t), rx.video.errors - b


sink = Sink()
rx = nm.Receiver({"pc_id": "pctest1", "device": "", "buffer_ms": 40, "sync_ms": 0, "webcam": False,
                  "phone_ip": IP, "phones": {}})
if "--webcam" in sys.argv:
    real = rx.camera
    assert real.start(), real.error

    class Both(Sink):
        def write(self, nv12):
            super().write(nv12)
            real.write(nv12)
    sink = Both()
rx.video.camera = sink
rx.start()
assert until(lambda: rx.status()[0] == "pair", 15), rx.status()


def confirm(code, name):
    shown = f"{code[:3]} {code[3:]}"
    ok = until(lambda: find(shown, screen()), 20)
    check("pairing code matches on both screens", ok)
    tap("Codes match")
    return bool(ok)


rx.pair(confirm)
check("connected", until(lambda: rx.connected, 10), rx.status())
check("camera starts off", not rx.info.get("cam"), rx.info)
adb("logcat", "-c")
tap("Use camera")
check("camera on: video arrives", until(lambda: rx.video.active, 15), rx.info)
fps, errors = measure()
check("default mode", fps > 24 and not errors, f"{rx.video.size} {fps:.1f} fps, {rx.video.mbps:.1f} Mbps, delay {rx.video.delay_ms} ms")
snapshot("default")
check("phone stats arrive", until(lambda: "battery" in rx.stats and "rssi" in rx.stats, 6), rx.stats)
print("   stats:", {k: rx.stats.get(k) for k in ("battery", "charging", "temp", "rssi", "link", "band", "fps", "mbps", "lens")})

lenses = [l for l in ("0.6x", "1x", "3x", "Front") if find(l, screen()) or (tap(l, 3) and True)]
print("lenses shown:", lenses)
for lens in lenses:
    tap(lens)
    fps, errors = measure(3)
    check(f"lens {lens}", fps > 20 and rx.video.active, f"{rx.video.size} {fps:.1f} fps, turn {rx.video.turn}")
    snapshot("lens_" + lens)
tap("1x")

heights = [(l, w) for l, w in (("720p", (1280, 720)), ("1440p", (2560, 1440)), ("4K", (3840, 2160)),
                               ("1080p", (1920, 1080))) if tap(l, 2) or l in ("720p", "1080p")]
print("resolutions shown:", [l for l, _ in heights])
for label, want in heights:
    tap(label)
    ok = until(lambda: rx.video.size == want and rx.video.active, 10)
    fps, errors = measure(3)
    check(label, ok and fps > 20, f"{rx.video.size} {fps:.1f} fps")
if find("60 fps", screen()) or tap("60 fps", 4):
    tap("60 fps")
    fps, errors = measure(4)
    check("60 fps", fps > 52, f"{rx.video.size} {fps:.1f} fps, {rx.video.mbps:.1f} Mbps, delay {rx.video.delay_ms} ms")
    tap("30 fps")
    time.sleep(2)

for label, low, high in (("2 Mbps", 0.5, 4), ("12 Mbps", 3, 18)):
    tap(label)
    measure(3)
    check("bitrate " + label, low < rx.video.mbps < high, f"{rx.video.mbps:.1f} Mbps")
tap("Auto")
tap("HEVC")
fps, errors = measure(4)
check("HEVC, or falls back to H.264 if the phone cannot", fps > 15 and rx.video.active, f"{rx.info.get('codec')} {fps:.1f} fps")
tap("H.264")
time.sleep(2)
tap("Mirror")
check("mirror reaches the PC", until(lambda: rx.info.get("mirror") is True, 5))
tap("Mirror")
check("mirror off", until(lambda: rx.info.get("mirror") is False, 5))
for label in ("Torch", "Lock focus", "Lock exposure"):
    if tap(label, 4):
        time.sleep(1)
        fps, _ = measure(1.5)
        check(label + " keeps video going", fps > 20, f"{fps:.1f} fps")
        tap(label, 4)

# camera and microphone are independent
audio = rx.last_seq
time.sleep(1)
check("mic runs alongside", rx.last_seq is not None and rx.last_seq > (audio or 0))
tap("Use microphone")
check("mic off, camera still on", until(lambda: rx.info.get("mic") is False, 5) and rx.video.active)
tap("Use microphone")
check("mic back on", until(lambda: time.monotonic() - rx.last_audio < 0.5, 5))

# leaving the app must not stop the camera
adb("shell", "input keyevent KEYCODE_HOME")
time.sleep(3)
fps, _ = measure(3)
check("keeps streaming in the background", fps > 20, f"{fps:.1f} fps")
adb("shell", f"am start -n {APP}/com.networkmic.app.MainActivity")
time.sleep(2)
fps, _ = measure(2)
check("and when reopened", fps > 20, f"{fps:.1f} fps")

tap("Use camera")
check("camera off: placeholder", until(lambda: not rx.video.active and not rx.info.get("cam"), 6))
time.sleep(1)
tap("Use camera")
check("camera on again", until(lambda: rx.video.active, 10))
tap("Use camera")
crash = adb("logcat", "-d", "-s", "AndroidRuntime:E")
check("no crash", "com.cammic" not in crash and "networkmic" not in crash, crash[-600:] if "mic" in crash else "")
check("no decoding errors", rx.video.errors == 0, rx.video.errors)
rx.stop()
print(f"{sum(results)}/{len(results)} passed")
sys.exit(not all(results))
