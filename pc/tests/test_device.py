"""End-to-end test of the receiver against the real app on an emulator (or a phone over adb).

The app must be installed, permitted, freshly cleared and started. On an emulator, forward
the port first:  adb emu redir add udp:50555:50555   and   adb emu redir add tcp:50555:50555
Usage: python test_device.py ADB [IP]      (IP defaults to 127.0.0.1)
"""
import base64
import os
import re
import socket
import subprocess
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import network_mic as nm
import secure

ADB = sys.argv[1]
IP = sys.argv[2] if len(sys.argv) > 2 else "127.0.0.1"
nm.save_config = lambda cfg: None      # never touch the user's real settings
results = []


def adb(*args):
    return subprocess.run([ADB, *args], capture_output=True, text=True, encoding="utf-8", errors="replace").stdout


def screen():
    adb("shell", "uiautomator dump /sdcard/ui.xml")
    return adb("shell", "cat /sdcard/ui.xml")


def tap(text):
    m = re.search(r'text="%s"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % re.escape(text), screen())
    if not m:
        return False
    x1, y1, x2, y2 = map(int, m.groups())
    adb("shell", f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    return True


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


def receiver(pc_id, phones=None):
    r = nm.Receiver({"pc_id": pc_id, "device": "", "buffer_ms": 40, "phone_ip": IP, "phones": phones or {}})
    r.packets = 0
    inner = r._on_audio

    def count(data, addr):
        r.packets += 1
        inner(data, addr)

    r._on_audio = count
    r.start()
    return r


rx = receiver("pca1")
check("finds the phone and offers Pair", until(lambda: rx.status()[0] == "pair", 10), rx.status())

# the user presses Deny on the phone
seen = []


def confirm_then(button):
    def confirm(code, name):
        shown = f"{code[:3]} {code[3:]}"
        match = until(lambda: f'text="{shown}"' in screen(), 20)
        seen.append(match)
        tap(button)
        return True
    return confirm


try:
    rx.pair(confirm_then("Deny"))
    denied = False
except secure.Denied:
    denied = True
check("Deny on the phone refuses pairing", denied and not rx.cfg["phones"])
rx.pair(confirm_then("Codes match"))
check("both screens showed the same code", seen == [True, True])
check("pairs and streams", until(lambda: rx.status()[0] == "ok", 10), rx.status())

n, lost = rx.packets, rx.lost
time.sleep(10)
rate = (rx.packets - n) / 10
check("audio arrives at about 100 packets/s", 95 <= rate <= 105, f"{rate:.0f}/s, lost {rx.lost - lost}")

desc = re.search(r'content-desc="Mute"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', screen())
if desc:
    x1, y1, x2, y2 = map(int, desc.groups())
    adb("shell", f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
check("muted state", until(lambda: rx.status()[0] == "muted", 5), rx.status())
desc = re.search(r'content-desc="Unmute"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', screen())
if desc:
    x1, y1, x2, y2 = map(int, desc.groups())
    adb("shell", f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
check("unmuted again", until(lambda: rx.status()[0] == "ok", 5), rx.status())

# attackers, while the real PC streams
old = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
old.settimeout(2)
old.sendto(b"NMIC1 HELLO pca1 thief", (IP, nm.PORT))
try:
    got = old.recv(2000)
except OSError:
    got = b""
check("old unencrypted hello is ignored", got == b"", got[:20])

s = socket.create_connection((IP, nm.PORT), timeout=5)
secure.send_msg(s, secure.HELLO, b"pca1", os.urandom(32), secure.public_bytes(secure.new_key()))
secure.recv_msg(s, secure.HELLO_OK, 3)
secure.send_msg(s, secure.FINISH, os.urandom(32))
try:
    refused = s.recv(10) == b""
except OSError:
    refused = True
check("COPIED PC ID is refused and does not disturb the stream",
      refused and until(lambda: rx.status()[0] == "ok", 1))

for _ in range(20):
    g = socket.create_connection((IP, nm.PORT), timeout=5)
    g.sendall(os.urandom(300))
    g.close()
time.sleep(1)
check("flood of garbage does not disturb the stream", rx.status()[0] == "ok", rx.status())

# a second, genuinely paired PC
other = receiver("pcb2")
until(lambda: other.status()[0] == "pair", 10)
other.pair(confirm_then("Codes match"))
check("second paired PC is told the phone is busy", until(lambda: other.refused == "busy", 6), other.status())
check("first PC keeps streaming", rx.status()[0] == "ok")
rx.stop()
check("second PC takes over after the first quits", until(lambda: other.status()[0] == "ok", 10), other.status())

tap("Stop")
check("Stop on the phone ends the stream", until(lambda: other.session is None, 5))
tap("Start")
check("reconnects by itself after Start", until(lambda: other.status()[0] == "ok", 12), other.status())
wrong = {k: {"name": "x", "key": base64.b64encode(os.urandom(32)).decode()} for k in other.cfg["phones"]}
other.stop()
thief = receiver("pcb2", wrong)
check("receiver with the wrong key never connects", not until(lambda: thief.connected, 6), thief.status())
thief.stop()
crash = adb("logcat", "-d", "-s", "AndroidRuntime:E")
check("phone app did not crash", "com.cammic.app" not in crash)
print(f"{sum(results)}/{len(results)} passed")
sys.exit(not all(results))
