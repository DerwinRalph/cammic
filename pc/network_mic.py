"""Network Mic - Windows receiver.

Finds the phone running the Network Mic app on the local network, receives its
microphone audio over UDP and plays it into an output device. Point it at a
virtual cable (e.g. "CABLE Input" from VB-CABLE) and other programs can use the
cable's recording side ("CABLE Output") as a microphone.

Protocol (UDP, phone listens on PORT):
  PC -> phone  "NMIC1 FIND"                 broadcast discovery
  phone -> PC  "NMIC1 HERE <model>"
  PC -> phone  "NMIC1 HELLO <pcid> <name>"  once a second, keeps the stream alive
  phone -> PC  "NMIC1 OK <model>" | PENDING | DENIED | BUSY
  phone -> PC  b"NMA1" + seq(u32 BE) + flags(u8) + PCM16LE mono 48 kHz
               flags bit0 = muted (no payload)
  PC -> phone  "NMIC1 BYE <pcid>"
"""
import json
import math
import os
import select
import socket
import struct
import threading
import time
import uuid

import numpy as np
import sounddevice as sd

PORT = 50555
RATE = 48000
MAGIC = b"NMA1"
BYTES_PER_MS = RATE * 2 // 1000
CONFIG_PATH = os.path.join(os.environ.get("APPDATA", os.path.expanduser("~")),
                           "NetworkMic", "config.json")


def load_config():
    cfg = {"pc_id": uuid.uuid4().hex[:16], "device": "", "buffer_ms": 40, "phone_ip": ""}
    try:
        with open(CONFIG_PATH, encoding="utf-8") as f:
            cfg.update(json.load(f))
    except (OSError, ValueError):
        pass
    return cfg


def save_config(cfg):
    try:
        os.makedirs(os.path.dirname(CONFIG_PATH), exist_ok=True)
        with open(CONFIG_PATH, "w", encoding="utf-8") as f:
            json.dump(cfg, f, indent=2)
    except OSError:
        pass


def list_output_devices(rescan=False):
    """WASAPI output devices as [(index, name)]."""
    if rescan:
        sd._terminate()
        sd._initialize()
    wasapi = next((i for i, h in enumerate(sd.query_hostapis()) if "WASAPI" in h["name"]), None)
    return [(d["index"], d["name"]) for d in sd.query_devices()
            if d["hostapi"] == wasapi and d["max_output_channels"] > 0]


class Receiver:
    def __init__(self, cfg):
        self.cfg = cfg
        self.lock = threading.Lock()
        self.buf = bytearray()
        self.playing = False
        self.min_fill = None          # lowest buffer fill since the last drift check
        self.stream = None
        self.stream_error = ""
        self.channels = 2

        self.phone_ip = None          # where HELLOs go
        self.found_at = 0.0
        self.phone_name = ""
        self.ctrl = ("", 0.0)         # last control reply from the phone, and when
        self.last_audio = 0.0
        self.muted = False
        self.last_seq = None
        self.lost = 0
        self.level = 0.0              # peak of the latest packet, 0..1

        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._net_loop, daemon=True)
        self._main_sock = None

    # ---------- audio output ----------

    def open_output(self, device_index):
        self.close_output()
        self.stream_error = ""
        if device_index is None:
            return
        try:
            info = sd.query_devices(device_index)
            self.channels = min(2, info["max_output_channels"])
            self.stream = sd.OutputStream(
                samplerate=RATE, channels=self.channels, dtype="int16",
                device=device_index, latency="low", callback=self._callback,
                extra_settings=sd.WasapiSettings(auto_convert=True))
            self.stream.start()
        except Exception as e:  # PortAudio reports device problems in many shapes
            self.stream = None
            self.stream_error = str(e)

    def close_output(self):
        if self.stream is not None:
            try:
                self.stream.close()
            except Exception:
                pass
            self.stream = None

    def _callback(self, outdata, frames, _time, _status):
        need = frames * 2
        target = self.cfg["buffer_ms"] * BYTES_PER_MS
        with self.lock:
            if not self.playing and len(self.buf) >= target:
                self.playing = True
                self.min_fill = None
            if not self.playing:
                outdata.fill(0)
                return
            chunk = bytes(self.buf[:need])
            del self.buf[:need]
            if len(chunk) < need:      # ran dry: pad with silence and rebuffer
                self.playing = False
            fill = len(self.buf)
            if self.min_fill is None or fill < self.min_fill:
                self.min_fill = fill
        mono = np.frombuffer(chunk, dtype="<i2")
        n = len(mono)
        outdata[:n] = mono[:, None]
        outdata[n:] = 0

    # ---------- network ----------

    def start(self):
        self._thread.start()

    def stop(self):
        self._stop.set()
        s, ip = self._main_sock, self.phone_ip
        if s and ip:
            try:
                s.sendto(f"NMIC1 BYE {self.cfg['pc_id']}".encode(), (ip, PORT))
            except OSError:
                pass
        self.close_output()

    @property
    def connected(self):
        return time.monotonic() - self.last_audio < 1.5

    def status(self):
        """(state, text) for the UI."""
        now = time.monotonic()
        if self.connected:
            if self.muted:
                return "muted", f"Connected to {self.phone_name or 'phone'} — muted on the phone"
            return "ok", f"Connected to {self.phone_name or 'phone'}"
        word, at = self.ctrl
        if now - at < 3:
            if word == "PENDING":
                return "wait", "Phone found — tap Allow on the phone"
            if word == "DENIED":
                return "bad", "This PC was denied on the phone"
            if word == "BUSY":
                return "bad", "Phone is already streaming to another PC"
            if word == "OK":
                return "wait", "Connecting…"
        return "wait", "Searching — open Network Mic on the phone and press Start"

    def buffered_ms(self):
        return len(self.buf) // BYTES_PER_MS

    def _net_loop(self):
        main = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        main.bind(("", 0))
        self._main_sock = main
        disc = {}                      # local ip -> broadcast socket
        next_tick = 0.0
        next_drift = time.monotonic() + 5
        while not self._stop.is_set():
            now = time.monotonic()
            if now >= next_tick:
                next_tick = now + 1.0
                self._tick(main, disc, now)
            if now >= next_drift:
                next_drift = now + 5
                self._trim_drift()
            try:
                readable, _, _ = select.select([main, *disc.values()], [], [], 0.1)
            except (OSError, ValueError):
                continue
            for s in readable:
                try:
                    data, addr = s.recvfrom(4096)
                except OSError:        # Windows reports ICMP "port unreachable" here
                    continue
                if s is main:
                    self._on_main(data, addr)
                elif data.startswith(b"NMIC1 HERE") and not self.cfg["phone_ip"]:
                    if self.phone_ip != addr[0] and not self.connected:
                        self.phone_ip = addr[0]
                    if self.phone_ip == addr[0]:
                        self.found_at = time.monotonic()

    def _tick(self, main, disc, now):
        manual = self.cfg["phone_ip"].strip()
        if manual:
            self.phone_ip = manual
        elif self.phone_ip and not self.connected and now - self.found_at > 10:
            self.phone_ip = None       # phone went away; go back to searching

        if self.phone_ip:
            hello = f"NMIC1 HELLO {self.cfg['pc_id']} {socket.gethostname()}".encode()
            try:
                main.sendto(hello, (self.phone_ip, PORT))
            except OSError:
                pass

        if manual or self.connected:
            return
        # Broadcast from every local address: with several adapters (VPN, virtual
        # switches) Windows would otherwise pick just one of them.
        try:
            ips = {ip for ip in socket.gethostbyname_ex(socket.gethostname())[2]
                   if not ip.startswith("127.")}
        except OSError:
            ips = set()
        for ip in set(disc) - ips:
            disc.pop(ip).close()
        for ip in ips - set(disc):
            try:
                s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                s.bind((ip, 0))
                disc[ip] = s
            except OSError:
                pass
        for ip, s in disc.items():
            subnet = ip.rsplit(".", 1)[0] + ".255"
            for dest in ("255.255.255.255", subnet):
                try:
                    s.sendto(b"NMIC1 FIND", (dest, PORT))
                except OSError:
                    pass

    def _on_main(self, data, addr):
        if addr[0] != self.phone_ip:
            return
        now = time.monotonic()
        if data[:4] == MAGIC and len(data) >= 9:
            seq, flags = struct.unpack_from(">IB", data, 4)
            last = self.last_seq
            if last is not None and seq <= last and last - seq < 1000:
                return                 # late or duplicate packet
            muted = bool(flags & 1)
            # The phone skips sequence numbers while muted; those are not losses.
            if last is not None and 0 < seq - last - 1 < 1000 and not (muted or self.muted):
                self.lost += seq - last - 1
            self.last_seq = seq
            self.last_audio = self.found_at = now
            self.muted = muted
            pcm = data[9:len(data) - ((len(data) - 9) & 1)]
            if self.muted or not pcm:
                self.level = 0.0
                return
            self.level = float(np.abs(np.frombuffer(pcm, dtype="<i2").astype(np.int32)).max()) / 32768
            limit = (self.cfg["buffer_ms"] + 150) * BYTES_PER_MS
            with self.lock:
                self.buf += pcm
                if len(self.buf) > limit:   # output stalled or not open: keep latency bounded
                    del self.buf[:len(self.buf) - self.cfg["buffer_ms"] * BYTES_PER_MS]
        elif data.startswith(b"NMIC1 "):
            parts = data.decode("utf-8", "replace").split(" ", 2)
            if len(parts) >= 2:
                self.ctrl = (parts[1], now)
                if parts[1] == "OK" and len(parts) == 3:
                    self.phone_name = parts[2]

    def _trim_drift(self):
        """The phone's clock runs slightly faster or slower than the sound card's.
        If the buffer never dipped near empty in the last few seconds, latency has
        crept up, so drop the surplus."""
        target = self.cfg["buffer_ms"] * BYTES_PER_MS
        with self.lock:
            low, self.min_fill = self.min_fill, None
            if self.playing and low is not None and low > target + 10 * BYTES_PER_MS:
                drop = (low - target // 2) & ~1
                del self.buf[:drop]


# ---------- UI ----------

def run_gui():
    import tkinter as tk
    from tkinter import ttk
    import webbrowser

    cfg = load_config()
    rx = Receiver(cfg)

    try:
        # Without its own ID, Windows groups the window under Python's taskbar icon.
        import ctypes
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("NetworkMic.Receiver")
    except Exception:
        pass

    root = tk.Tk()
    root.title("Network Mic")
    # The exe unpacks icon.ico next to the code; from source it sits beside this file.
    import sys
    icon_path = os.path.join(getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__))), "icon.ico")
    try:
        root.iconbitmap(icon_path)
    except Exception:
        pass
    root.resizable(False, False)
    pad = {"padx": 14, "pady": 6}
    frame = ttk.Frame(root, padding=6)
    frame.grid()

    # status
    top = ttk.Frame(frame)
    top.grid(row=0, column=0, sticky="w", **pad)
    dot = tk.Canvas(top, width=14, height=14, highlightthickness=0)
    dot.grid(row=0, column=0, padx=(0, 8))
    dot_id = dot.create_oval(2, 2, 13, 13, fill="#999", outline="")
    status_var = tk.StringVar()
    ttk.Label(top, textvariable=status_var, font=("Segoe UI", 11, "bold"),
              wraplength=380, justify="left").grid(row=0, column=1, sticky="w")

    meter = tk.Canvas(frame, width=400, height=14, bg="#2b2b2b", highlightthickness=0)
    meter.grid(row=1, column=0, **pad)
    bar = meter.create_rectangle(0, 0, 0, 14, fill="#3ddc84", outline="")
    stats_var = tk.StringVar()
    ttk.Label(frame, textvariable=stats_var, foreground="#666").grid(row=2, column=0, sticky="w", padx=14)

    # output device
    box = ttk.LabelFrame(frame, text="Play the phone's audio into", padding=8)
    box.grid(row=3, column=0, sticky="ew", **pad)
    device_var = tk.StringVar()
    combo = ttk.Combobox(box, textvariable=device_var, state="readonly", width=46)
    combo.grid(row=0, column=0)
    devices = []
    NONE = "(none — pick an output)"

    def apply_device(*_):
        name = device_var.get()
        index = next((i for i, n in devices if n == name), None)
        cfg["device"] = name if index is not None else ""
        save_config(cfg)
        rx.open_output(index)
        if rx.stream_error:
            hint_var.set("Could not open that device: " + rx.stream_error)
        elif index is None:
            hint_var.set("No output selected, so nothing is being played yet.")
        elif "cable" in name.lower() or "virtual" in name.lower():
            hint_var.set('Now choose "CABLE Output" as the microphone in Discord, OBS, Windows, etc.')
        else:
            hint_var.set("This is a normal playback device — you will just hear the phone. "
                         "To use it as a microphone, select a virtual cable.")

    def refresh(rescan=True):
        nonlocal devices
        rx.close_output()
        devices = list_output_devices(rescan)
        names = [n for _, n in devices]
        combo["values"] = [NONE] + names
        cable = next((n for n in names if "cable input" in n.lower()), None)
        has_cable.set(bool(cable))
        choice = cfg["device"] if cfg["device"] in names else (cable or NONE)
        device_var.set(choice)
        apply_device()

    ttk.Button(box, text="Rescan", width=8, command=refresh).grid(row=0, column=1, padx=(8, 0))
    hint_var = tk.StringVar()
    ttk.Label(box, textvariable=hint_var, wraplength=390, justify="left",
              foreground="#555").grid(row=1, column=0, columnspan=2, sticky="w", pady=(6, 0))
    has_cable = tk.BooleanVar()
    cable_row = ttk.Frame(box)
    ttk.Label(cable_row, text="No virtual cable found. Install VB-CABLE (free), then Rescan.",
              foreground="#b00020").grid(row=0, column=0)
    ttk.Button(cable_row, text="Get VB-CABLE",
               command=lambda: webbrowser.open("https://vb-audio.com/Cable/")).grid(row=0, column=1, padx=8)
    has_cable.trace_add("write", lambda *_: cable_row.grid_remove() if has_cable.get()
                        else cable_row.grid(row=2, column=0, columnspan=2, sticky="w", pady=(6, 0)))
    combo.bind("<<ComboboxSelected>>", apply_device)

    # settings
    opts = ttk.LabelFrame(frame, text="Connection", padding=8)
    opts.grid(row=4, column=0, sticky="ew", **pad)
    buf_label = tk.StringVar()

    def on_buffer(v):
        cfg["buffer_ms"] = int(float(v) / 10) * 10
        buf_label.set(f"Buffer: {cfg['buffer_ms']} ms  (lower = less delay, higher = fewer dropouts)")

    ttk.Label(opts, textvariable=buf_label).grid(row=0, column=0, columnspan=3, sticky="w")
    scale = ttk.Scale(opts, from_=20, to=200, length=390, command=on_buffer)
    scale.set(cfg["buffer_ms"])
    scale.grid(row=1, column=0, columnspan=3, pady=(0, 8))
    scale.bind("<ButtonRelease-1>", lambda _e: save_config(cfg))

    ttk.Label(opts, text="Phone IP (leave empty to find it automatically):").grid(row=2, column=0, sticky="w")
    ip_var = tk.StringVar(value=cfg["phone_ip"])
    ip_entry = ttk.Entry(opts, textvariable=ip_var, width=16)
    ip_entry.grid(row=2, column=1, padx=6)

    def set_ip(*_):
        cfg["phone_ip"] = ip_var.get().strip()
        if not cfg["phone_ip"]:
            rx.phone_ip = None
        save_config(cfg)
        root.focus()

    ttk.Button(opts, text="Set", width=5, command=set_ip).grid(row=2, column=2)
    ip_entry.bind("<Return>", set_ip)

    colors = {"ok": "#3ddc84", "muted": "#f5a623", "wait": "#999999", "bad": "#e5484d"}
    shown = [0.0]

    def poll():
        state, text = rx.status()
        status_var.set(text)
        dot.itemconfigure(dot_id, fill=colors[state])
        level = rx.level if state == "ok" else 0.0
        db = 20 * math.log10(level) if level > 1e-4 else -80
        frac = max(0.0, min(1.0, (db + 60) / 60))
        shown[0] = max(frac, shown[0] - 0.04)
        meter.coords(bar, 0, 0, 400 * shown[0], 14)
        meter.itemconfigure(bar, fill="#e5484d" if level > 0.98 else "#3ddc84")
        if tray is not None and tray.title != "Network Mic — " + text:
            tray.title = ("Network Mic — " + text)[:120]
        if state in ("ok", "muted"):
            stats_var.set(f"buffered {rx.buffered_ms()} ms · lost packets {rx.lost}")
        else:
            stats_var.set("")
        root.after(50, poll)

    # Minimizing hides the window to the notification area and keeps streaming;
    # the X button quits. Tray callbacks run on another thread, so they hand
    # the work to Tk's thread with root.after.
    tray = None

    def show_window():
        root.deiconify()
        root.lift()
        root.focus_force()

    def on_close():
        save_config(cfg)
        rx.stop()
        if tray is not None:
            tray.stop()
        root.destroy()

    try:
        import pystray
        from PIL import Image
        tray = pystray.Icon(
            "NetworkMic", Image.open(icon_path), "Network Mic",
            pystray.Menu(
                pystray.MenuItem("Show", lambda: root.after(0, show_window), default=True),
                pystray.MenuItem("Quit", lambda: root.after(0, on_close)),
            ))
        tray.run_detached()

        def on_unmap(event):
            if event.widget is root and root.state() == "iconic":
                root.withdraw()

        root.bind("<Unmap>", on_unmap)
    except Exception:
        tray = None                    # no tray support: minimize behaves normally

    root.protocol("WM_DELETE_WINDOW", on_close)
    refresh(rescan=False)
    rx.start()
    poll()
    root.mainloop()


if __name__ == "__main__":
    run_gui()
