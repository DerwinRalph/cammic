# CamMic

Use your Android phone as a **microphone and webcam for your Windows PC**, over Wi-Fi.

- **`CamMic.apk`**: the phone app (source in `android/`)
- **`CamMic.exe`**: the Windows app, a single 6 MB file with nothing else to install (source in `desktop/`)

Download both from the [Releases](../../releases) page.

## Features

**Microphone**
- The phone's own multi-mic **noise removal**, which takes out fans and room noise, close up or across the room
- **Auto level** keeps your voice at a steady volume whether you are near or far, without turning up the room in pauses
- Sensitivity from −20 to +30 dB, a limiter so loud words never clip, and a choice of phone mic, wired headset or USB mic
- **Mute** from the phone, the PC window or the tray icon. Nothing recorded leaves the phone while muted.

**Camera**
- Every lens the phone offers (on a Galaxy S25: 0.6×, 1×, 3× and front) with smooth zoom
- **720p, 1080p, 1440p and 4K**, 30 or 60 fps, H.264 or HEVC, 2–80 Mbps or automatic bitrate
- Shows up in Windows as a webcam called **CamMic**: works in Meet, Zoom, Teams, OBS and the Camera app, at up to 4K
- **Manual controls**: ISO, shutter speed, white balance, focus distance, brightness, focus and exposure locks
- Low light boost, torch, mirror, rotation, and tap-to-focus on the phone
- Decoding and scaling on the PC's graphics card

**Windows app**
- Native Windows 11 look, light or dark like Windows
- **Every phone setting can be changed from the PC**, and changes show on both
- Live preview with resolution, frame rate, bitrate, delay and GPU time
- Phone status: battery, temperature, Wi-Fi signal, ping, lost packets
- Snapshots (right-click the preview), 15-second sound samples, lip-sync delay
- Lives in the tray when minimized; **Disconnect** and **Mute** from the tray menu

**Private by design**
- Pairing with a 6-digit code that both screens must show. Matching codes prove nobody is in between.
- Everything is encrypted (P-256 key exchange, AES-256-GCM) with fresh keys on every connection.
- Nothing goes through the internet: phone and PC talk directly on your Wi-Fi.

## Requirements

- **PC:** Windows 11, 64-bit. The webcam needs Windows 11 (the microphone part may run on Windows 10, but that is untested).
  "N" editions of Windows need the free Media Feature Pack.
- **Phone:** Android 12 or newer. HEVC needs Microsoft's HEVC Video Extensions on the PC; H.264 works everywhere.
- **Microphone in other apps:** [VB-CABLE](https://vb-audio.com/Cable/) (free). Windows does not let ordinary
  programs add a microphone, so CamMic plays the phone's sound into "CABLE Input" and other apps record
  from "CABLE Output".
- Phone and PC on the **same Wi-Fi**. Guest networks and "AP isolation" block phone-to-PC traffic.

## Setup (once)

1. **PC:** install VB-CABLE and restart if it asks.
2. **Phone:** copy `CamMic.apk` to it and open it to install (allow installs from that source).
3. **PC:** run `CamMic.exe`. On the **Camera** page, click **Install driver** and accept the Windows prompt.
4. **Phone:** open CamMic and press **Start**. On the PC, press **Pair**, check that both screens show
   the same code, then confirm on both.

## Every day

1. Run `CamMic.exe` on the PC and press **Start** in CamMic on the phone. They connect by themselves.
2. In other apps, choose **CABLE Output** as the microphone and **CamMic** as the camera.

If the PC keeps searching, type the address the phone shows ("This phone: …") into
**Connection → Phone IP address**.

## Building from source

- **Webcam driver** (`vcam/`): run `vcam\build.bat` (needs the Microsoft C++ Build Tools). Do this first:
  the Windows app includes the driver it builds.
- **Windows app** (`desktop/`): `cargo build --release` (Rust, plus the WebView2 that comes with Windows 11).
  The result is `desktop\target\release\cammic.exe`.
- **Phone app** (`android/`): `gradlew.bat assembleRelease`, or open the folder in Android Studio. Release
  builds are signed only when `%USERPROFILE%\.cammic\signing.properties` exists (`storeFile`, `storePassword`,
  `keyAlias`, `keyPassword`); otherwise use `assembleDebug`.
- **Tests:** `cargo test` in `desktop/`, `gradlew.bat testDebugUnitTest` in `android/`, and
  `desktop/tests/emulator_test.py` for an end-to-end run against the phone app on an Android emulator.

## How it works

The PC finds the phone with a broadcast on port 50555, then opens an encrypted connection to it. Sound
travels as 10 ms UDP packets (48 kHz mono); video travels over the encrypted connection as H.264 or HEVC
frames, which the PC decodes on its graphics card and hands to the CamMic webcam driver, a user-mode
Media Foundation virtual camera. Because the PC starts every conversation, Windows Firewall needs no rule.
