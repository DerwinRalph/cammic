"""End-to-end test of the Windows app against the real phone app on an Android emulator.

It needs only Python's standard library and adb (Android SDK platform-tools).

Before running:
  1. Start an emulator with a camera (any recent Pixel image) and install CamMic.apk on it.
  2. Forward the CamMic port to it once per emulator start:
       adb -s emulator-5554 emu redir add udp:50555:50555
       adb -s emulator-5554 emu redir add tcp:50555:50555
  3. Build the Windows app: cargo build --profile fast   (in desktop/)

Run:  py desktop/tests/emulator_test.py [path to cammic.exe] [emulator serial]

It opens CamMic on the emulator, grants its permissions and presses Start, then runs
`cammic.exe --selftest 127.0.0.1`, which pairs, connects and checks audio, video, settings,
snapshots, sample recording and Disconnect. This script taps "Codes match" on the phone during
pairing and switches the camera on when asked. Every line printed starts with PASS or FAIL.
The self-test never touches the user's own settings, webcam or saved pairings.
"""
import os
import re
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
EXE = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "..", "target", "fast", "cammic.exe")
SERIAL = sys.argv[2] if len(sys.argv) > 2 else "emulator-5554"
ADB = os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk", "platform-tools", "adb.exe")
APP = "com.cammic.app"


def adb(*args):
    return subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, text=True, errors="replace").stdout


def screen():
    for _ in range(5):
        x = adb("shell", "uiautomator dump /sdcard/cammic.xml >/dev/null && cat /sdcard/cammic.xml")
        if "<hierarchy" in x:
            return x
        time.sleep(1)
    return ""


def find(text, xml=None):
    m = re.search(r'text="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % re.escape(text), xml or screen())
    return tuple(map(int, m.groups())) if m else None


def tap(box):
    adb("shell", f"input tap {(box[0] + box[2]) // 2} {(box[1] + box[3]) // 2}")


def start_app():
    for p in ("RECORD_AUDIO", "CAMERA", "POST_NOTIFICATIONS"):
        adb("shell", "pm", "grant", APP, "android.permission." + p)
    adb("shell", "am", "force-stop", APP)
    adb("shell", "am", "start", "-n", f"{APP}/com.networkmic.app.MainActivity")
    for _ in range(10):
        time.sleep(1)
        b = find("Start")
        if b:
            tap(b)
            time.sleep(2)
            return True
    return False


def main():
    if not os.path.exists(EXE):
        sys.exit(f"Build the app first: {EXE} not found")
    if not start_app():
        sys.exit("Could not press Start in CamMic on the emulator")
    code = [None]

    def confirm_on_phone():
        # tap "Codes match" once the phone shows the same code as the PC
        while code[0] is None:
            time.sleep(0.3)
        for _ in range(40):
            x = screen()
            if f"{code[0][:3]} {code[0][3:]}" in x:
                print("PASS phone shows the same code", flush=True)
            b = find("Codes match", x)
            if b:
                tap(b)
                return
            time.sleep(0.5)

    threading.Thread(target=confirm_on_phone, daemon=True).start()
    proc = subprocess.Popen([EXE, "--selftest", "127.0.0.1"], stdout=subprocess.PIPE, text=True)
    failed = False
    for line in proc.stdout:
        line = line.rstrip()
        print(line, flush=True)
        failed |= line.startswith("FAIL")
        if line.startswith("CODE "):
            code[0] = line.split()[1]
        if line.startswith("CAMERA_ON"):
            for _ in range(12):
                b = find("Use camera")
                if b:
                    tap(b)
                    break
                adb("shell", "input swipe 60 600 60 1600 300")
    proc.wait()
    sys.exit(1 if failed or proc.returncode else 0)


if __name__ == "__main__":
    main()
