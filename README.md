# CamMic

Use an Android phone as a microphone for a Windows PC over Wi-Fi.

- `CamMic.apk` — the phone app (source in `android/`)
- `CamMic.exe` — the Windows receiver (source in `pc/network_mic.py`)

Download both from the repository's Releases page.

## One-time setup

1. **PC: install VB-CABLE** from https://vb-audio.com/Cable/ (free) and reboot if it asks.
   Windows has no way for a normal program to appear as a microphone; the virtual cable is
   the piece that does that. The receiver plays the phone's audio into "CABLE Input", and
   other programs record it from "CABLE Output".
2. **Phone: install `CamMic.apk`** (copy it over and open it; allow installing from that source).

## Every time

1. PC: double-click `CamMic.exe`. It selects "CABLE Input" by itself when VB-CABLE is installed.
2. Phone: open CamMic and press **Start**. Both must be on the same Wi-Fi.
3. First time only: the phone asks whether to allow this PC. Tap **Allow**.
4. In Discord / OBS / Windows sound settings, choose **CABLE Output** as the microphone.

Minimizing the receiver hides it in the notification area (tray) and it keeps running;
click the tray icon to bring it back. The X button quits it.

If the PC keeps saying "Searching", type the address shown on the phone ("This phone: …")
into the receiver's *Phone IP* box and press Set. Guest Wi-Fi networks and "AP isolation"
on the router block phone-to-PC traffic entirely.

## Phone controls

- **Mute** — the big round button, or the Mute action on the notification. Nothing recorded leaves the phone while muted.
- **Sensitivity** — −20 to +30 dB, with Low / Normal / High / Boost presets, or **Auto level** to let the app hold your voice at a steady volume. A limiter stops boosted audio from crackling.
- **Microphone** — Auto, or a specific phone mic (bottom, top/back), wired headset or USB mic.
- **Sound processing** — *Voice call* (echo cancelling and noise suppression, close to the phone),
  *Distance* (an arm's length away), *Standard*, or *Raw*.
  *Act like a phone call* (off by default) may be needed for Samsung's Mic mode tile, but makes
  other apps' media much quieter while the mic is on.

## Building

- Phone: open `android/` in Android Studio, or run `gradlew.bat assembleDebug` there with
  `JAVA_HOME` set to Android Studio's `jbr` folder. If Gradle fails with "Unable to establish
  loopback connection", set
  `JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir="<any folder on D:>"` first.
- PC: `pc/CamMic.bat` runs the receiver from source (needs Python 3; it creates `pc/.venv` on first run).
  To rebuild the exe, from `pc/`:
  `.venv\Scripts\python -m PyInstaller --onefile --windowed --name CamMic --icon "%CD%\icon.ico" --add-data "%CD%\icon.ico;." --hidden-import pystray._win32 --distpath .. --workpath build --specpath build network_mic.py`

## How it works

The phone listens on UDP port 50555. The PC finds it with a broadcast, then says hello once a
second; the phone streams 48 kHz mono 16-bit audio back in 10 ms packets to an approved PC.
Because the PC starts the conversation, Windows Firewall needs no rule. The audio is not
encrypted, so use it on a network you trust.
