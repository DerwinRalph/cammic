"""CamMic - Windows receiver.

Finds the phone running the CamMic app on the local network, receives its
microphone audio over UDP and plays it into an output device. Point it at a
virtual cable (e.g. "CABLE Input" from VB-CABLE) and other programs can use the
cable's recording side ("CABLE Output") as a microphone.

Protocol (phone listens on PORT, UDP and TCP; pairing and encryption are in secure.py):
  PC -> phone  UDP "NMIC2 FIND"                       broadcast discovery
  phone -> PC  UDP "NMIC2 HERE <phone id> <model>"
  PC <-> phone TCP pairing, then an encrypted session that stays open
  PC -> phone  UDP sealed ping, twice a second        shows the phone where to send audio
  phone -> PC  UDP sealed audio: seq, flags, PCM16LE mono 48 kHz
               flags bit0 = muted (no audio inside)
Inside the TCP session every record starts with a type byte:
  0  JSON, both ways: ping/pong (clock offset), info (what the phone sends and how to
     show it), stats (battery, heat, Wi-Fi, camera, every 2 s), key (the PC needs a key frame)
  2  video frame, phone -> PC: flags (1 key, 2 HEVC), u64 capture time in us, Annex B data
"""
import base64
import json
import math
import os
import select
import socket
import sys
import threading
import time
import uuid

import numpy as np
import sounddevice as sd

import secure
import video

PORT = 50555
RATE = 48000
PAIR_SECONDS = 75
BYTES_PER_MS = RATE * 2 // 1000
CONFIG_PATH = os.path.join(os.environ.get("APPDATA", os.path.expanduser("~")),
                           "CamMic", "config.json")


def load_config():
    cfg = {"pc_id": uuid.uuid4().hex[:16], "device": "", "buffer_ms": 40, "phone_ip": "",
           "phones": {}, "sync_ms": 0, "webcam": True}
    try:
        with open(CONFIG_PATH, encoding="utf-8") as f:
            cfg.update(json.load(f))
    except (OSError, ValueError):
        pass
    return cfg


def save_config(cfg):
    try:
        os.makedirs(os.path.dirname(CONFIG_PATH), exist_ok=True)
        temp = CONFIG_PATH + ".new"
        with open(temp, "w", encoding="utf-8") as f:
            json.dump(cfg, f, indent=2)
        os.replace(temp, CONFIG_PATH)
    except OSError:
        pass


def log(text):
    """A small log of connections and problems, next to the settings."""
    try:
        path = os.path.join(os.path.dirname(CONFIG_PATH), "log.txt")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        if os.path.exists(path) and os.path.getsize(path) > 200_000:
            os.replace(path, path + ".old")
        with open(path, "a", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + text + "\n")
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

        self.phone = None             # (ip, phone id) last discovered
        self.found_at = 0.0
        self.phone_name = ""
        self.session = None
        self.session_ip = ""
        self.refused = ""             # why the last connection attempt failed
        self.pairing = False
        self.info = {}                # the phone's latest "info" message
        self.camera = video.VirtualCamera()
        self.video = video.VideoPipe(self.camera, lambda: self.send({"t": "key"}))
        self.best_rtt = None
        self.next_ping = 0.0
        self.last_audio = 0.0
        self.muted = False
        self.last_seq = None
        self.lost = 0
        self.level = 0.0              # peak of the latest packet, 0..1
        self.paused = False           # the user pressed Disconnect
        self.stats = {}               # the phone's latest "stats" message
        self.rtt_ms = None            # latest round trip to the phone

        self._stop = threading.Event()
        self._threads = [threading.Thread(target=t, daemon=True) for t in (self._net_loop, self._link_loop)]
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
        target = self.target_ms * BYTES_PER_MS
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
        self.video.start()
        for t in self._threads:
            t.start()

    def stop(self):
        self._stop.set()
        if self.session:
            self.session.close()
        self.close_output()
        self.video.stop()
        self.camera.stop()

    @property
    def target_ms(self):
        """How much audio to hold back: the buffer, plus the delay that lines it up with the video."""
        return self.cfg["buffer_ms"] + self.cfg["sync_ms"]

    @property
    def connected(self):
        return self.session is not None

    def disconnect(self):
        """Stay away from the phone until reconnect()."""
        self.paused = True
        session = self.session
        if session:
            session.close()

    def reconnect(self):
        self.paused = False

    def send(self, message):
        session = self.session
        if session:
            try:
                session.send(b"\0" + json.dumps(message).encode())
            except OSError:
                pass

    def status(self):
        """(state, text) for the UI."""
        now = time.monotonic()
        if self.connected:
            on = []
            mic = self.info.get("mic", True)
            if mic:
                on.append("muted" if self.muted else "mic on")
            if self.info.get("cam"):
                on.append("camera on")
            text = f"Connected to {self.phone_name or 'phone'} — {', '.join(on) or 'mic and camera off'}"
            return ("muted" if mic and self.muted else "ok"), text
        if self.paused:
            return "wait", "Disconnected — press Connect to use the phone again"
        if self.pairing:
            return "wait", "Pairing — compare the code on both screens"
        if self.phone and now - self.found_at < 5:
            if self.phone[1] not in self.cfg["phones"] or self.refused == "unpaired":
                return "pair", f"Found {self.phone_name} — press Pair"
            if self.refused == "busy":
                return "bad", "Phone is already streaming to another PC"
            if self.refused:
                return "bad", "Could not connect: " + self.refused
            return "wait", "Connecting…"
        return "wait", "Searching — open CamMic on the phone and press Start"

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
                next_tick = now + 0.5
                self._tick(main, disc)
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
                if data.startswith(b"NMIC2 HERE "):
                    parts = data.decode("utf-8", "replace").split(" ", 3)
                    current = self.phone and time.monotonic() - self.found_at < 5
                    wanted = self.cfg["phone_ip"].strip()
                    # Keep to one phone while it answers, preferring one that is paired.
                    if len(parts) == 4 and (not wanted or addr[0] == wanted) and (
                            not current or self.phone[0] == addr[0]
                            or (parts[2] in self.cfg["phones"] and self.phone[1] not in self.cfg["phones"])):
                        self.phone = (addr[0], parts[2])
                        self.phone_name = parts[3]
                        self.found_at = time.monotonic()
                elif s is main:
                    self._on_audio(data, addr)

    def _tick(self, main, disc):
        session, ip = self.session, self.session_ip
        if session:
            try:
                main.sendto(session.ping(), (ip, PORT))
            except OSError:
                pass
            if time.monotonic() >= self.next_ping:
                self.next_ping = time.monotonic() + 1
                self.send({"t": "ping", "c": time.perf_counter_ns() // 1000})
        if self.connected:
            return
        manual = self.cfg["phone_ip"].strip()
        if manual:
            try:
                main.sendto(b"NMIC2 FIND", (manual, PORT))
            except OSError:
                pass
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
                    s.sendto(b"NMIC2 FIND", (dest, PORT))
                except OSError:
                    pass

    def _on_audio(self, data, addr):
        session = self.session
        if not session or addr[0] != self.session_ip:
            return
        opened = session.open_audio(data)
        if not opened:
            return
        seq, flags, pcm = opened
        last = self.last_seq
        if last is not None and seq <= last:
            return                     # late, duplicate or replayed
        now = time.monotonic()
        muted = bool(flags & 1)
        # The phone skips sequence numbers while muted; those are not losses.
        if last is not None and not (muted or self.muted):
            self.lost += seq - last - 1
        self.last_seq = seq
        self.last_audio = now
        self.muted = muted
        pcm = pcm[:len(pcm) & ~1]
        if muted or not pcm:
            self.level = 0.0
            return
        self.level = float(np.abs(np.frombuffer(pcm, dtype="<i2").astype(np.int32)).max()) / 32768
        limit = (self.target_ms + 150) * BYTES_PER_MS
        with self.lock:
            self.buf += pcm
            if len(self.buf) > limit:   # output stalled or not open: keep latency bounded
                del self.buf[:len(self.buf) - self.target_ms * BYTES_PER_MS]

    # ---------- pairing and session ----------

    def _dial(self, ip):
        s = socket.create_connection((ip, PORT), timeout=5)
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        return s

    def pair(self, confirm):
        """Pair with the discovered phone; confirm(code, name) asks the user. Blocking."""
        phone = self.phone
        if not phone:
            raise secure.SecureError("no phone found")
        self.pairing = True
        try:
            with self._dial(phone[0]) as s:
                s.settimeout(10)

                def ask(code, name):
                    ok = confirm(code, name)
                    s.settimeout(PAIR_SECONDS)   # the phone's user may be slower
                    return ok

                phone_id, name, key = secure.pair(s, self.cfg["pc_id"], socket.gethostname(), ask)
            self.cfg["phones"][phone_id] = {"name": name, "key": base64.b64encode(key).decode()}
            save_config(self.cfg)
            self.refused = ""
        finally:
            self.pairing = False

    def _link_loop(self):
        while not self._stop.wait(1.0):
            phone = self.phone
            known = self.cfg["phones"].get(phone[1]) if phone else None
            if not known or self.paused or self.pairing or time.monotonic() - self.found_at > 5:
                continue
            try:
                s = self._dial(phone[0])
                try:
                    session = secure.connect(s, self.cfg["pc_id"], base64.b64decode(known["key"]))
                    s.settimeout(6)        # the phone answers our pings every second
                    self.refused, self.last_seq, self.best_rtt = "", None, None
                    self.info, self.muted, self.stats, self.rtt_ms = {}, False, {}, None
                    self.video.reset()
                    self.session_ip, self.session = phone[0], session
                    log("connected to " + self.phone_name)
                    while True:
                        self._on_record(session.recv())
                finally:
                    if self.session:
                        log(f"disconnected: {sys.exc_info()[1]!r}")
                    self.session, self.info, self.stats, self.rtt_ms = None, {}, {}, None
                    self.level = 0.0
                    self.video.message = "Phone not connected"
                    s.close()
            except secure.Denied as e:
                self.refused = e.reason
            except secure.SecureError as e:
                self.refused = "" if str(e) == "connection closed" else str(e)
            except (OSError, ValueError, KeyError, TypeError):
                self.refused = ""

    def _on_record(self, data):
        if data[:1] == b"\2":
            self.video.feed(data)
            return
        if data[:1] != b"\0":
            return
        message = json.loads(data[1:])
        if not isinstance(message, dict):
            return
        if message.get("t") == "pong":
            # The quickest round trip gives the best estimate of the phone's clock.
            now = time.perf_counter_ns() // 1000
            rtt = now - message["c"]
            self.rtt_ms = rtt / 1000
            if self.best_rtt is None or rtt <= self.best_rtt:
                self.best_rtt = rtt
                self.video.clock_offset = message["p"] - (message["c"] + rtt / 2)
            else:
                self.best_rtt += 200       # the clocks drift: let old estimates expire
        elif message.get("t") == "stats":
            self.stats = message
        elif message.get("t") == "info":
            self.info = message
            turn = message.get("rot")
            self.video.turn = turn if turn in (0, 90, 180, 270) else 0
            self.video.mirror = bool(message.get("mirror"))
            self.video.message = "Starting camera…" if message.get("cam") else "Camera off"

    def _trim_drift(self):
        """The phone's clock runs slightly faster or slower than the sound card's.
        If the buffer never dipped near empty in the last few seconds, latency has
        crept up, so drop the surplus."""
        target = self.target_ms * BYTES_PER_MS
        with self.lock:
            low, self.min_fill = self.min_fill, None
            if self.playing and low is not None and low > target + 10 * BYTES_PER_MS:
                drop = (low - target // 2) & ~1
                del self.buf[:drop]


# ---------- UI ----------

def windows_dark():
    """True when Windows apps are set to dark mode."""
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                            r"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize") as k:
            return winreg.QueryValueEx(k, "AppsUseLightTheme")[0] == 0
    except OSError:
        return False


def wifi_quality(rssi):
    return "excellent" if rssi >= -55 else "good" if rssi >= -67 else "fair" if rssi >= -75 else "weak"


THERMAL = {0: "", 1: "warm", 2: "warm", 3: "hot", 4: "very hot", 5: "very hot", 6: "very hot"}


def phone_rows(rx):
    """(label, value) lines describing the connected phone, from its latest stats."""
    s = rx.stats
    if not rx.connected or not s:
        return []
    rows = []
    if s.get("battery") is not None:
        rows.append(("Battery", f"{s['battery']}%" + ("  charging" if s.get("charging") else "")))
    if s.get("temp"):
        heat = THERMAL.get(s.get("thermal", 0), "")
        rows.append(("Temperature", f"{s['temp']:.0f} °C" + (f"  ({heat})" if heat else "")))
    if s.get("rssi") is not None:
        wifi = f"{wifi_quality(s['rssi'])}  ({s['rssi']} dBm"
        wifi += f", {s['band']}" if s.get("band") else ""
        wifi += f", {s['link']} Mbps)" if s.get("link") else ")"
        rows.append(("Wi-Fi", wifi))
    network = []
    if rx.rtt_ms is not None:
        network.append(f"ping {rx.rtt_ms:.0f} ms")
    network.append(f"lost audio packets {rx.lost}")
    network.append(f"sound buffered {rx.buffered_ms()} ms")
    rows.append(("Network", "  ·  ".join(network)))
    if rx.info.get("mic", True):
        rows.append(("Mic mode", s.get("processing", "") + ("  (muted)" if rx.muted else "")))
    return rows


def run_gui(asked_to_show=lambda: False):
    import tkinter as tk
    from tkinter import ttk
    from tkinter import messagebox
    import webbrowser

    cfg = load_config()
    rx = Receiver(cfg)

    try:
        # Without its own ID, Windows groups the window under Python's taskbar icon.
        import ctypes
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("CamMic.Receiver")
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        pass

    root = tk.Tk()
    root.title("CamMic")
    # The exe unpacks icon.ico next to the code; from source it sits beside this file.
    icon_path = os.path.join(getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__))), "icon.ico")
    try:
        root.iconbitmap(icon_path)
    except Exception:
        pass
    root.resizable(False, False)

    # ---------- look: Windows 11 style, light or dark like Windows ----------
    style = ttk.Style()
    palette = {}
    dark_now = [None]

    def apply_theme():
        dark = windows_dark()
        if dark == dark_now[0]:
            return
        dark_now[0] = dark
        try:
            import sv_ttk
            sv_ttk.set_theme("dark" if dark else "light")
        except Exception:
            pass
        palette.update(
            hint="#9a9a9a" if dark else "#5f5f5f",
            track="#3a3a3a" if dark else "#e3e3e3",
            view="#101010" if dark else "#202020",
            error="#ff6b6b" if dark else "#c42b1c",
        )
        style.configure("Hint.TLabel", foreground=palette["hint"])
        style.configure("Error.TLabel", foreground=palette["error"])
        style.configure("Status.TLabel", font=("Segoe UI Semibold", 12))
        style.configure("Name.TLabel", foreground=palette["hint"])
        style.configure("Section.TLabel", font=("Segoe UI Semibold", 11))
        try:
            meter.configure(bg=palette["track"])
            view.configure(bg=palette["view"])
        except NameError:              # the first call comes before they exist
            pass
        try:
            # Dark title bar to match
            hwnd = ctypes.windll.user32.GetParent(root.winfo_id())
            value = ctypes.c_int(1 if dark else 0)
            ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(value), ctypes.sizeof(value))
        except Exception:
            pass

    apply_theme()
    outer = ttk.Frame(root, padding=16)
    outer.grid()
    left = ttk.Frame(outer)
    left.grid(row=0, column=0, sticky="n")
    right = ttk.Frame(outer)
    right.grid(row=0, column=1, sticky="n", padx=(16, 0))
    LEFT_W = 430

    def card(parent, title, row):
        box = ttk.LabelFrame(parent, text=" " + title + " ", padding=12)
        box.grid(row=row, column=0, sticky="ew", pady=(0, 12))
        box.columnconfigure(0, weight=1)
        return box

    def hint(parent, var=None, text="", **grid):
        label = ttk.Label(parent, textvariable=var, text=text, style="Hint.TLabel",
                          wraplength=grid.pop("wrap", LEFT_W - 30), justify="left")
        label.grid(sticky="w", **grid)
        return label

    # ---------- status ----------
    head = ttk.Frame(left)
    head.grid(row=0, column=0, sticky="ew", pady=(0, 10))
    head.columnconfigure(1, weight=1)
    dot = tk.Canvas(head, width=14, height=14, highlightthickness=0, bd=0)
    dot.grid(row=0, column=0, padx=(2, 10))
    dot_id = dot.create_oval(1, 1, 13, 13, fill="#999", outline="")
    status_var = tk.StringVar()
    ttk.Label(head, textvariable=status_var, style="Status.TLabel", wraplength=LEFT_W - 110,
              justify="left").grid(row=0, column=1, sticky="w")
    buttons = ttk.Frame(head)
    buttons.grid(row=0, column=2, sticky="e")

    meter = tk.Canvas(left, width=LEFT_W, height=10, highlightthickness=0, bd=0, bg=palette["track"])
    meter.grid(row=1, column=0, sticky="w", pady=(0, 14))
    bar = meter.create_rectangle(0, 0, 0, 10, fill="#3ddc84", outline="")

    # ---------- phone ----------
    phone_box = card(left, "Phone", 2)
    phone_box.columnconfigure(1, weight=1)
    phone_labels = []
    phone_empty = hint(phone_box, text="Not connected.", row=0, column=0, columnspan=2)

    def show_phone():
        rows = phone_rows(rx)
        if not rows:
            phone_empty.grid()
        else:
            phone_empty.grid_remove()
        while len(phone_labels) < len(rows):
            i = len(phone_labels)
            name = ttk.Label(phone_box, style="Name.TLabel")
            value = ttk.Label(phone_box)
            name.grid(row=i + 1, column=0, sticky="w", padx=(0, 16), pady=1)
            value.grid(row=i + 1, column=1, sticky="w", pady=1)
            phone_labels.append((name, value))
        for i, (name, value) in enumerate(phone_labels):
            if i < len(rows):
                name.configure(text=rows[i][0])
                value.configure(text=rows[i][1])
                name.grid()
                value.grid()
            else:
                name.grid_remove()
                value.grid_remove()

    # ---------- microphone ----------
    box = card(left, "Microphone", 3)
    ttk.Label(box, text="Play the phone's microphone into").grid(row=0, column=0, columnspan=2, sticky="w")
    device_var = tk.StringVar()
    combo = ttk.Combobox(box, textvariable=device_var, state="readonly", width=40)
    combo.grid(row=1, column=0, sticky="ew", pady=(4, 0))
    devices = []
    NONE = "(none — pick an output)"
    hint_var = tk.StringVar()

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
            hint_var.set('Now choose "CABLE Output" as the microphone in Discord, Meet, OBS, Windows, etc.')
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

    ttk.Button(box, text="Rescan", command=refresh).grid(row=1, column=1, padx=(8, 0), pady=(4, 0))
    hint(box, hint_var, row=2, column=0, columnspan=2, pady=(6, 0))
    has_cable = tk.BooleanVar()
    cable_row = ttk.Frame(box)
    ttk.Label(cable_row, text="No virtual cable found. Install VB-CABLE (free), then Rescan.",
              style="Error.TLabel").grid(row=0, column=0)
    ttk.Button(cable_row, text="Get VB-CABLE",
               command=lambda: webbrowser.open("https://vb-audio.com/Cable/")).grid(row=0, column=1, padx=8)
    has_cable.trace_add("write", lambda *_: cable_row.grid_remove() if has_cable.get()
                        else cable_row.grid(row=3, column=0, columnspan=2, sticky="w", pady=(6, 0)))
    combo.bind("<<ComboboxSelected>>", apply_device)

    def slider(parent, row, title, explain, key, low, high):
        """A labelled slider over cfg[key] in steps of 10 ms; returns nothing."""
        var = tk.StringVar()

        def moved(v):
            cfg[key] = int(float(v) / 10) * 10
            var.set(f"{title}: {cfg[key]} ms")

        ttk.Label(parent, textvariable=var).grid(row=row, column=0, columnspan=2, sticky="w", pady=(12, 0))
        hint(parent, text=explain, row=row + 1, column=0, columnspan=2)
        scale = ttk.Scale(parent, from_=low, to=high, command=moved)
        scale.set(cfg[key])
        moved(cfg[key])
        scale.grid(row=row + 2, column=0, columnspan=2, sticky="ew", pady=(4, 0))
        scale.bind("<ButtonRelease-1>", lambda _e: save_config(cfg))

    slider(box, 4, "Wi-Fi buffer",
           "Sound held back to ride out Wi-Fi hiccups. Lower = less delay, higher = fewer crackles and dropouts.",
           "buffer_ms", 20, 200)

    # ---------- connection ----------
    opts = card(left, "Connection", 4)
    ttk.Label(opts, text="Phone IP").grid(row=0, column=0, sticky="w")
    ip_row = ttk.Frame(opts)
    ip_row.grid(row=1, column=0, sticky="w", pady=(4, 0))
    ip_var = tk.StringVar(value=cfg["phone_ip"])
    ip_entry = ttk.Entry(ip_row, textvariable=ip_var, width=18)
    ip_entry.grid(row=0, column=0)

    def set_ip(*_):
        cfg["phone_ip"] = ip_var.get().strip()
        rx.phone = None
        save_config(cfg)
        root.focus()

    ttk.Button(ip_row, text="Set", command=set_ip).grid(row=0, column=1, padx=(8, 0))
    ip_entry.bind("<Return>", set_ip)
    hint(opts, text="Leave empty to find the phone automatically.", row=2, column=0, pady=(4, 0))

    # ---------- camera ----------
    cam = card(right, "Camera", 0)
    black = b"P6 1 1 255 " + bytes(3)
    picture = tk.PhotoImage(data=black, format="PPM")
    view = tk.Canvas(cam, width=video.PREVIEW_W, height=video.PREVIEW_H, highlightthickness=0, bd=0,
                     bg=palette["view"])
    view.grid(row=0, column=0, columnspan=2)
    view_id = view.create_image(0, 0, anchor="nw", image=picture)
    video_var = tk.StringVar()
    hint(cam, video_var, row=1, column=0, columnspan=2, pady=(8, 0), wrap=video.PREVIEW_W)

    slider(cam, 2, "Lip sync",
           "Extra delay for the mic so your voice lines up with your lips on camera. "
           "Raise it if people hear words before they see your mouth move. Not needed without the camera.",
           "sync_ms", 0, 400)

    webcam_on = tk.BooleanVar(value=cfg["webcam"])
    webcam_hint = tk.StringVar()
    install_text = tk.StringVar()
    installed = [None]

    def update_webcam(*_):
        cfg["webcam"] = webcam_on.get()
        save_config(cfg)
        state = video.camera_state()
        if cfg["webcam"] and state != "missing":
            rx.camera.start()
        else:
            rx.camera.stop()
        if state == "ok":
            install_button.grid_remove()
        else:
            install_text.set("Install webcam driver…" if state == "missing" else "Update webcam driver…")
            install_button.grid(row=5, column=1, sticky="e", pady=(12, 0))
        if state == "missing":
            webcam_hint.set("Install the webcam driver once (Windows asks for administrator permission) "
                            "to use the phone in Meet, Zoom, OBS and other programs.")
        elif state == "outdated":
            webcam_hint.set("This CamMic comes with a newer webcam driver than the one installed. "
                            "Updating asks for administrator permission once.")
        elif rx.camera.error:
            webcam_hint.set(rx.camera.error)
        elif rx.camera.started:
            webcam_hint.set('Choose "CamMic (Windows Virtual Camera)" as the camera in other programs. '
                            "Any resolution from the phone is sent to them as 1080p.")
        else:
            webcam_hint.set("The webcam is hidden from other programs.")

    def install_webcam():
        install_button.state(["disabled"])
        rx.camera.stop()

        def work():
            ok = video.ask_install()
            installed[0] = "" if ok else "The webcam driver was not installed."

        threading.Thread(target=work, daemon=True).start()

    install_button = ttk.Button(cam, textvariable=install_text, command=install_webcam)
    ttk.Checkbutton(cam, text="Show as a webcam in Windows", variable=webcam_on,
                    command=update_webcam).grid(row=5, column=0, sticky="w", pady=(12, 0))
    hint(cam, webcam_hint, row=6, column=0, columnspan=2, pady=(6, 0), wrap=video.PREVIEW_W)

    retry_at = [0.0]

    def video_line():
        v, s = rx.video, rx.stats
        if not v.active:
            return "Switch the camera on in CamMic on the phone." if rx.connected else ""
        w, h = v.size
        parts = ["4K" if h >= 2160 or w >= 2160 else f"{min(w, h)}p", f"{v.fps:.0f} fps", f"{v.mbps:.1f} Mbps"]
        parts.append(rx.info.get("codec", "").upper().replace("H264", "H.264"))
        if s.get("lens"):
            parts.append("lens " + s["lens"] + (f" (zoom {s['zoom']:.1f}x)" if s.get("zoom") else ""))
        if v.delay_ms is not None:
            parts.append(f"delay {v.delay_ms:.0f} ms")
        if rx.info.get("hot"):
            parts.append("phone is hot: reduced quality")
        if rx.camera.in_use:
            parts.append("in use by a program")
        return "  ·  ".join(p for p in parts if p)

    def poll_camera():
        nonlocal picture
        if asked_to_show():
            show_window()
        if cfg["webcam"] and not rx.camera.started and installed[0] is None and time.monotonic() > retry_at[0]:
            retry_at[0] = time.monotonic() + 5
            if rx.camera.error:
                log(rx.camera.error)
                update_webcam()
        if installed[0] is not None:
            problem, installed[0] = installed[0], None
            install_button.state(["!disabled"])
            update_webcam()
            if problem:
                webcam_hint.set(problem)
        rx.video.want_preview = root.state() == "normal"
        ppm = rx.video.take_preview() if rx.video.want_preview else None
        if ppm:
            picture = tk.PhotoImage(data=ppm, format="PPM")
            view.itemconfigure(view_id, image=picture)
        video_var.set(video_line())
        root.after(80, poll_camera)

    # ---------- pairing: the handshake runs on its own thread and asks the question on Tk's ----------
    pair_result = []

    def start_pairing():
        def confirm(code, name):
            done, answer = threading.Event(), []

            def ask():
                answer.append(messagebox.askyesno(
                    "Pair with " + name,
                    f"{code[:3]} {code[3:]}\n\nDoes {name} show the same code?", parent=root))
                done.set()

            root.after(0, ask)
            done.wait()
            return answer[0]

        def work():
            try:
                rx.pair(confirm)
            except secure.Denied:
                pair_result.append("Pairing was declined.")
            except (secure.SecureError, OSError) as e:
                pair_result.append(f"Pairing failed: {e}")

        threading.Thread(target=work, daemon=True).start()

    pair_button = ttk.Button(buttons, text="Pair", style="Accent.TButton", command=start_pairing)
    link_text = tk.StringVar()

    def toggle_link():
        if rx.paused:
            rx.reconnect()
        else:
            rx.disconnect()

    link_button = ttk.Button(buttons, textvariable=link_text, command=toggle_link)
    link_button.grid(row=0, column=1, padx=(8, 0))
    colors = {"ok": "#3ddc84", "muted": "#f5a623", "wait": "#999999", "bad": "#e5484d", "pair": "#4c8bf5"}
    shown = [0.0]
    ticks = [0]

    def poll():
        state, text = rx.status()
        status_var.set(text)
        if state == "pair":
            pair_button.grid(row=0, column=0)
        else:
            pair_button.grid_remove()
        link_text.set("Connect" if rx.paused else "Disconnect")
        if pair_result:
            messagebox.showwarning("CamMic", pair_result.pop(), parent=root)
        dot.configure(bg=style.lookup("TFrame", "background") or "#fff")
        dot.itemconfigure(dot_id, fill=colors[state])
        level = rx.level if state == "ok" and time.monotonic() - rx.last_audio < 1 else 0.0
        db = 20 * math.log10(level) if level > 1e-4 else -80
        frac = max(0.0, min(1.0, (db + 60) / 60))
        shown[0] = max(frac, shown[0] - 0.04)
        meter.coords(bar, 0, 0, LEFT_W * shown[0], 10)
        meter.itemconfigure(bar, fill="#e5484d" if level > 0.98 else "#3ddc84")
        if tray is not None and tray.title != "CamMic — " + text:
            tray.title = ("CamMic — " + text)[:120]
        ticks[0] += 1
        if ticks[0] % 10 == 0:
            show_phone()
        if ticks[0] % 60 == 0:
            apply_theme()              # follow Windows if it switches between light and dark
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
            "CamMic", Image.open(icon_path), "CamMic",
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
    dark_now[0] = None
    apply_theme()                      # again, now that the window exists
    refresh(rescan=False)
    update_webcam()
    rx.start()
    poll()
    poll_camera()
    root.mainloop()


def only_copy():
    """A Windows event that a second copy signals to bring the first one's window back,
    or None if another copy is already running (and has been signalled)."""
    import ctypes
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    k.CreateEventW.restype = ctypes.c_void_p
    k.SetEvent.argtypes = [ctypes.c_void_p]
    k.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
    event = k.CreateEventW(None, False, False, "Local\\CamMic.Show")
    if ctypes.get_last_error() == 183:     # already exists
        ctypes.windll.user32.AllowSetForegroundWindow(-1)
        k.SetEvent(event)
        return None
    return lambda: k.WaitForSingleObject(event, 0) == 0


if __name__ == "__main__":
    if "--install-camera" in sys.argv:
        sys.exit(video.install_camera())
    if "--uninstall-camera" in sys.argv:
        sys.exit(video.install_camera(remove=True))
    asked_to_show = only_copy()
    if asked_to_show:
        run_gui(asked_to_show)
