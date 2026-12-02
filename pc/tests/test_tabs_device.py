"""Switching tabs, or a short disconnect, must not interrupt the camera.

Same set-up as test_camera_device.py. Usage: python test_tabs_device.py ADB SERIAL IP FOLDER
"""
import os
import re
import subprocess
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import network_mic as nm

ADB, SERIAL, IP, OUT = sys.argv[1:5]
nm.save_config = lambda cfg: None
nm.log = lambda text: print("   log:", text, flush=True)
results = []


def adb(*args, binary=False):
    r = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, timeout=60).stdout
    return r if binary else r.decode("utf-8", "replace")


def box(text):
    adb("shell", "uiautomator dump /sdcard/cammic.xml")
    m = re.search(r'text="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % re.escape(text), adb("shell", "cat /sdcard/cammic.xml"))
    return tuple(map(int, m.groups())) if m else None


def press(b):
    adb("shell", f"input tap {(b[0] + b[2]) // 2} {(b[1] + b[3]) // 2}")


def check(name, ok, note=""):
    results.append(bool(ok))
    print("PASS" if ok else "FAIL", name, note, flush=True)


def until(fn, seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if fn():
            return True
        time.sleep(0.1)
    return False


def closes():
    # the camera service's own record of who opened and closed it
    return len(re.findall(r": DISCONNECT device \d+ client for package com\.cammic\.app", adb("shell", "dumpsys media.camera")))


def shot(name):
    with open(os.path.join(OUT, name + ".png"), "wb") as f:
        f.write(adb("exec-out", "screencap", "-p", binary=True))


class Sink:
    started = in_use = False
    error = ""
    times = []

    def write(self, nv12):
        pass

    def stop(self):
        pass


rx = nm.Receiver({"pc_id": "pctabs1", "device": "", "buffer_ms": 40, "sync_ms": 0, "webcam": False, "phone_ip": IP, "phones": {}})
rx.camera = rx.video.camera = Sink()
arrivals = []
feed = rx.video.feed


def spy(data):
    arrivals.append(time.monotonic())
    feed(data)


rx.video.feed = spy
rx.start()
assert until(lambda: rx.status()[0] == "pair", 15), rx.status()
rx.pair(lambda code, name: until(lambda: box("Codes match"), 20) and (press(box("Codes match")) or True))
assert until(lambda: rx.connected, 10)
mic_tab, cam_tab = box("Microphone"), box("Camera")
press(cam_tab)
time.sleep(1)
if not rx.info.get("cam"):
    press(box("Use camera"))
check("video arrives", until(lambda: rx.video.active, 15))
time.sleep(4)
shot("tabs_before")


def longest_gap(since):
    t = [since] + [x for x in arrivals if x > since] + [time.monotonic()]
    return max(b - a for a, b in zip(t, t[1:]))


start = time.monotonic()
time.sleep(5)
usual = longest_gap(start)
opened = closes()
adb("logcat", "-c")
start = time.monotonic()
for _ in range(6):
    press(mic_tab)
    time.sleep(1.5)
    press(cam_tab)
    time.sleep(1.5)
gap = longest_gap(start)
check("12 tab switches without a freeze", gap < max(0.35, usual * 2), f"longest gap {gap * 1000:.0f} ms, usual {usual * 1000:.0f} ms")
shot("tabs_after")

press(mic_tab)
start = time.monotonic()
time.sleep(6)
check("camera keeps running on the Microphone tab", rx.video.active and longest_gap(start) < max(0.35, usual * 2), f"{rx.video.fps:.0f} fps")
was = rx.session
was.close()
check("reconnects on the Microphone tab", until(lambda: rx.connected and rx.session is not was and rx.video.active, 10))
check("camera never closed", closes() == opened, closes() - opened)

# Disconnect on the PC: no reconnecting until Connect
rx.disconnect()
time.sleep(4)
check("Disconnect keeps the PC away", not rx.connected and rx.status()[1].startswith("Disconnected"), rx.status())
rx.reconnect()
check("Connect brings it back", until(lambda: rx.connected, 10), rx.status())
opened = closes()

# with no PC for a while and no preview, it must still switch off
rx._stop.set()
rx.session.close()
check("camera stops when the PC is really gone", until(lambda: closes() == opened + 1, 18))
crash = adb("logcat", "-d", "-s", "AndroidRuntime:E")
check("no crash", "cammic" not in crash.lower(), crash[-500:] if "cammic" in crash.lower() else "")
print(f"{sum(results)}/{len(results)} passed")
sys.exit(not all(results))
