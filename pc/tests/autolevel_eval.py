"""Compares Auto level versions on simulated speech at several distances.

  python autolevel_eval.py make DIR     speech from Windows' own voice, then NAME.pcm files
  (run the AutoLevelFile unit test with NM_PCM_DIR=DIR)
  python autolevel_eval.py score DIR
"""
import os
import subprocess
import sys
import wave

import numpy as np

RATE, DIR = 48000, sys.argv[2]
TEXT = ("Hello, this is a test of the microphone. I am sitting about one foot away from the phone. "
        "The weather today is quite nice, so I might go for a walk later. Can you hear me clearly now?")
GAPS = 2.0     # seconds of room noise before, between and after


def speech():
    path = os.path.join(DIR, "tts.wav")
    parts = TEXT.split(". ")
    out = []
    for i, p in enumerate(parts):
        ps = ("Add-Type -AssemblyName System.Speech; $s=New-Object System.Speech.Synthesis.SpeechSynthesizer;"
              "$f=New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(48000,[System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen,"
              f"[System.Speech.AudioFormat.AudioChannel]::Mono); $s.SetOutputToWaveFile('{path}',$f); $s.Speak('{p}'); $s.Dispose()")
        subprocess.run(["powershell", "-NoProfile", "-Command", ps], check=True)
        with wave.open(path) as w:
            x = np.frombuffer(w.readframes(w.getnframes()), "<i2").astype(float)
        loud = np.flatnonzero(np.abs(x) > 200)
        out.append(x[loud[0]:loud[-1]])
    os.remove(path)
    return out


def rms_db(x):
    return 10 * np.log10(np.mean(x ** 2) / 32768 ** 2 + 1e-12)


def make():
    os.makedirs(DIR, exist_ok=True)
    parts = speech()
    rng = np.random.default_rng(1)
    gap = np.zeros(int(GAPS * RATE))
    clean, mask = [gap], [np.zeros(len(gap), bool)]
    for p in parts:
        clean += [p, gap]
        mask += [np.ones(len(p), bool), np.zeros(len(gap), bool)]
    clean, mask = np.concatenate(clean), np.concatenate(mask)
    clean *= 10 ** ((-20 - rms_db(clean[mask])) / 20)
    # room: a short exponential tail, and fan-like noise with low-frequency rumble
    n = int(0.3 * RATE)
    tail = rng.normal(size=n) * np.exp(-np.arange(n) / (0.07 * RATE))
    tail /= np.sqrt(np.sum(tail ** 2))
    pink = np.fft.irfft(np.fft.rfft(rng.normal(size=len(clean))) / np.maximum(1, np.sqrt(np.arange(len(clean) // 2 + 1) / 50)), len(clean))
    pink *= 32768 * 10 ** (-58 / 20) / np.std(pink)
    size = 1 << int(np.ceil(np.log2(len(clean) + n)))
    wet = np.fft.irfft(np.fft.rfft(clean, size) * np.fft.rfft(tail, size), size)[:len(clean)]
    for name, drop, reverb in (("close", 0, 0.08), ("one_foot", 14, 0.3), ("three_feet", 24, 0.6), ("quiet_to_loud", 18, 0.3)):
        x = (clean + wet * reverb) * 10 ** (-drop / 20)
        if name == "quiet_to_loud":
            x[len(x) // 2:] *= 10 ** (14 / 20)
        x = np.clip(x + pink, -32768, 32767).astype("<i2")
        x[:len(x) // 480 * 480].tofile(os.path.join(DIR, name + ".pcm"))
    np.save(os.path.join(DIR, "mask.npy"), mask)


def old(x):
    """The Auto level this replaces."""
    auto, limiter, out = 1.0, 1.0, np.empty(len(x))
    for i in range(0, len(x), 480):
        f = x[i:i + 480]
        rms = np.sqrt(np.mean(f ** 2))
        if rms > 60:
            want = np.clip(3277 / rms, 0.1, 31.6)
            auto += (want - auto) * (0.05 if want < auto else 0.005)
        peak = np.abs(f).max() * auto
        new = min(30000 / peak if peak > 30000 else 1, min(1, limiter * 1.06))
        out[i:i + 480] = f * auto * np.linspace(limiter, new, 480)
        limiter = new
    return out


def frames(x):
    return 10 * np.log10(np.mean(x[:len(x) // 480 * 480].reshape(-1, 480) ** 2, axis=1) / 32768 ** 2 + 1e-12)


def score():
    mask = np.load(os.path.join(DIR, "mask.npy"))
    print(f"{'':15}{'':5}{'speech':>9}{'pauses':>9}{'speech-':>9}{'gain':>9}")
    print(f"{'':15}{'':5}{'level':>9}{'level':>9}{'pauses':>9}{'wobble':>9}")
    for name in ("close", "one_foot", "three_feet", "quiet_to_loud"):
        x = np.fromfile(os.path.join(DIR, name + ".pcm"), "<i2").astype(float)
        m = mask[:len(x)]
        new = np.fromfile(os.path.join(DIR, name + ".out"), "<i2").astype(float)
        fm = m[:len(x) // 480 * 480].reshape(-1, 480).mean(axis=1)
        sp, quiet = fm == 1, fm == 0
        # judge after the first sentence, when it has settled, and late in each pause
        sp[:len(sp) // 4] = quiet[:len(quiet) // 4] = False
        late = quiet & np.roll(quiet, 120)
        for label, y in (("in", x), ("old", old(x)), ("new", new)):
            fy, fx = frames(y), frames(x)
            gain = fy - fx
            loud = sp & (fx > np.median(fx[sp]))
            # how much the gain moves from one frame to the next half second, within speech
            wobble = np.std([gain[i + 25] - gain[i] for i in range(len(gain) - 25) if loud[i] and loud[i + 25]])
            lv, nz = 10 * np.log10(np.mean(10 ** (fy[sp] / 10))), 10 * np.log10(np.mean(10 ** (fy[late] / 10)))
            print(f"{name if label == 'in' else '':15}{label:5}{lv:9.1f}{nz:9.1f}{lv - nz:9.1f}{wobble:9.2f}")


make() if sys.argv[1] == "make" else score()
