"""Checks the registered virtual camera by reading it the way other programs do (ffmpeg, DirectShow).

The DLL must be installed and registered first. Usage:
  python test_vcam.py PATH_TO_DLL PATH_TO_FFMPEG OUTPUT_FOLDER
Needs numpy (the receiver's .venv has it).
"""
import ctypes
import os
import subprocess
import sys
import threading
import time

import numpy as np

DLL, FFMPEG, OUT = sys.argv[1:4]
W, H = 1920, 1080
NAME = "CamMic (Windows Virtual Camera)"   # Windows adds the suffix
results = []


def check(name, ok, note=""):
    results.append(bool(ok))
    print("PASS" if ok else "FAIL", name, note, flush=True)


def ffmpeg(*args, timeout=40):
    p = subprocess.run([FFMPEG, "-hide_banner", *args], capture_output=True, timeout=timeout)
    return p.stdout, p.stderr.decode("utf-8", "replace")


def listed():
    return NAME in ffmpeg("-list_devices", "true", "-f", "dshow", "-i", "dummy")[1]


def capture(w, h, fps, seconds):
    """Raw grey frames read from the camera at that size, and ffmpeg's messages."""
    out, err = ffmpeg("-f", "dshow", "-rtbufsize", "300M", "-video_size", f"{w}x{h}", "-framerate", str(fps),
                      "-t", str(seconds), "-i", "video=" + NAME,
                      "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "gray", "-")
    n = len(out) // (w * h)
    return np.frombuffer(out[:n * w * h], np.uint8).reshape(n, h, w), err


cam = ctypes.WinDLL(DLL)
cam.NMCam_Start.restype = ctypes.c_long
cam.NMCam_Write.argtypes = [ctypes.c_char_p, ctypes.c_uint32]
cam.NMCam_Write.restype = ctypes.c_long

check("not listed before the app starts it", not listed())
hr = cam.NMCam_Start()
check("starts", hr == 0, hex(hr & 0xFFFFFFFF))
time.sleep(1)
check("other programs can see it", listed())

for w, h, fps in ((1920, 1080, 30), (1280, 720, 30), (1920, 1080, 59.999), (640, 360, 30)):   # ffmpeg sees 60 as 59.9999
    frames, err = capture(w, h, fps, 4)
    rate = len(frames) / 4
    check(f"test pattern {w}x{h}@{fps}", abs(rate - fps) < fps * 0.15, f"{rate:.1f} fps" if len(frames) else err[-300:])
    if len(frames):
        mid = frames[len(frames) // 2]
        check("  bars are bright on the left, dark on the right, and moving",
              mid[:, :w // 16].mean() > mid[:, -w // 16:].mean() + 60 and any((f != frames[0]).any() for f in frames[::9]))

# frames from the app: each carries its number as a solid brightness
stop = threading.Event()
sent = [0]


def feed():
    due = time.perf_counter()
    chroma = bytes([128]) * (W * H // 2)
    while not stop.is_set():
        data = bytes([40 + sent[0] % 150]) * (W * H) + chroma
        cam.NMCam_Write(data, len(data))
        sent[0] += 1
        due += 1 / 30
        time.sleep(max(0, due - time.perf_counter()))


threading.Thread(target=feed, daemon=True).start()
frames, err = capture(1920, 1080, 30, 5)
values = [int(f[540, 960]) for f in frames[15:]]
flat = len(values) > 0 and all(f.max() - f.min() <= 2 for f in frames[15:])
steps = [(b - a) % 150 for a, b in zip(values, values[1:])]
check("app frames arrive", len(values) > 90, f"{len(frames)} frames" if len(frames) else err[-300:])
check("no torn frames (every frame is one solid shade)", flat)
check("frames in order, few skipped", values and sum(1 for s in steps if s > 3) <= len(steps) * 0.05,
      f"steps {sorted(set(steps))}")
half, err = capture(1280, 720, 30, 3)
check("scales app frames to 720p", len(half) > 60 and all(f.max() - f.min() <= 2 for f in half[15:]))

# Windows gives a webcam to one program at a time: a second must not disturb the first
first = []
t = threading.Thread(target=lambda: first.append(len(capture(1920, 1080, 30, 5)[0])))
t.start()
time.sleep(2.5)
check("reports in use while read", bool(cam.NMCam_InUse()))
second = len(capture(1920, 1080, 30, 1)[0])
t.join()
check("a second program does not disturb the first", first[0] > 140, f"first {first[0]} frames, second {second}")
time.sleep(1.5)
check("reports idle when nobody reads", not cam.NMCam_InUse())

stop.set()
time.sleep(1.5)
frames, _ = capture(1920, 1080, 30, 2)
check("falls back to the pattern when the app stops sending", len(frames) and frames[-1].max() - frames[-1].min() > 100)

for i in range(5):
    cam.NMCam_Stop()
    cam.NMCam_Start()
time.sleep(1)
check("survives 5 restarts", len(capture(1280, 720, 30, 2)[0]) > 30)
ffmpeg("-y", "-f", "dshow", "-video_size", "1280x720", "-i", "video=" + NAME, "-frames:v", "1",
       os.path.join(OUT, "vcam.png"))
cam.NMCam_Stop()
time.sleep(1)
check("gone after stop", not listed())
print(f"{sum(results)}/{len(results)} passed")
sys.exit(not all(results))
