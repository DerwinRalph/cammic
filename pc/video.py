"""Video for CamMic: decodes the phone's stream and shows it as a Windows webcam."""
import collections
import ctypes
import filecmp
import os
import struct
import subprocess
import sys
import threading
import time
import winreg

import av
import numpy as np

W, H = 1920, 1080
CLSID = "{5B0B7A35-6C0E-4F0B-9C6A-7E0D7B1F4C21}"
INSTALL_DIR = os.path.join(os.environ.get("ProgramW6432", r"C:\Program Files"), "CamMic")
PREVIEW_SCALE = 4
PREVIEW_W, PREVIEW_H = W // PREVIEW_SCALE, H // PREVIEW_SCALE


# ---------- the webcam ----------

def bundled_dll():
    here = os.path.dirname(os.path.abspath(__file__))
    for path in (os.path.join(getattr(sys, "_MEIPASS", here), "NetworkCamera.dll"),
                 os.path.join(here, "..", "vcam", "build", "NetworkCamera.dll")):
        if os.path.exists(path):
            return os.path.abspath(path)
    return None


def registered_dll():
    try:
        key = winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, rf"Software\Classes\CLSID\{CLSID}\InprocServer32")
        with key:
            path = winreg.QueryValueEx(key, None)[0]
        return path if os.path.exists(path) else None
    except OSError:
        return None


def camera_state():
    """'ok', 'missing' or 'outdated'."""
    installed, ours = registered_dll(), bundled_dll()
    if not installed:
        return "missing"
    if ours and not filecmp.cmp(installed, ours, shallow=False):
        return "outdated"
    return "ok"


def _run(*args):
    return subprocess.run(args, capture_output=True, creationflags=subprocess.CREATE_NO_WINDOW).returncode


def install_camera(remove=False):
    """Runs with administrator rights, in its own process; returns an exit code."""
    regsvr = os.path.join(os.environ["SystemRoot"], "System32", "regsvr32.exe")
    old = registered_dll()
    if remove:
        code = _run(regsvr, "/s", "/u", old) if old else 0
    # The camera service may still hold the old file open.
    for service in ("FrameServerMonitor", "FrameServer"):
        _run("net", "stop", service)
    if remove:
        try:
            if old:
                os.remove(old)
                os.rmdir(os.path.dirname(old))
        except OSError:
            pass
        return code
    os.makedirs(INSTALL_DIR, exist_ok=True)
    target = os.path.join(INSTALL_DIR, "NetworkCamera.dll")
    with open(bundled_dll(), "rb") as src:
        data = src.read()
    with open(target, "wb") as dst:
        dst.write(data)
    return _run(regsvr, "/s", target)


def ask_install(remove=False):
    """Shows the Windows admin prompt and waits. True if it worked."""
    flag = "--uninstall-camera" if remove else "--install-camera"
    frozen = getattr(sys, "frozen", False)
    program = sys.executable
    params = flag if frozen else f'"{os.path.abspath(sys.argv[0])}" {flag}'

    class Info(ctypes.Structure):
        _fields_ = [("cbSize", ctypes.c_ulong), ("fMask", ctypes.c_ulong), ("hwnd", ctypes.c_void_p),
                    ("lpVerb", ctypes.c_wchar_p), ("lpFile", ctypes.c_wchar_p), ("lpParameters", ctypes.c_wchar_p),
                    ("lpDirectory", ctypes.c_wchar_p), ("nShow", ctypes.c_int), ("hInstApp", ctypes.c_void_p),
                    ("lpIDList", ctypes.c_void_p), ("lpClass", ctypes.c_wchar_p), ("hkeyClass", ctypes.c_void_p),
                    ("dwHotKey", ctypes.c_ulong), ("hIcon", ctypes.c_void_p), ("hProcess", ctypes.c_void_p)]

    info = Info(cbSize=ctypes.sizeof(Info), fMask=0x40, lpVerb="runas", lpFile=program, lpParameters=params, nShow=0)
    if not ctypes.windll.shell32.ShellExecuteExW(ctypes.byref(info)) or not info.hProcess:
        return False
    kernel = ctypes.windll.kernel32
    kernel.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
    kernel.GetExitCodeProcess.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong)]
    kernel.CloseHandle.argtypes = [ctypes.c_void_p]
    kernel.WaitForSingleObject(info.hProcess, 120_000)
    code = ctypes.c_ulong(1)
    kernel.GetExitCodeProcess(info.hProcess, ctypes.byref(code))
    kernel.CloseHandle(info.hProcess)
    return code.value == 0


class VirtualCamera:
    """The "CamMic" webcam. Exists only while started."""

    def __init__(self):
        self._dll = None
        self.started = False
        self.error = ""

    def start(self):
        if self.started:
            return True
        self.error = ""
        path = bundled_dll() or registered_dll()
        if not path or not registered_dll():
            self.error = "The webcam is not installed yet."
            return False
        try:
            if self._dll is None:
                self._dll = ctypes.WinDLL(path)
                self._dll.NMCam_Start.restype = ctypes.c_long
                self._dll.NMCam_Write.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
                self._dll.NMCam_Write.restype = ctypes.c_long
            hr = self._dll.NMCam_Start()
        except OSError as e:
            self.error = f"Could not load the webcam: {e}"
            return False
        if hr != 0:
            self.error = f"Windows would not start the webcam (0x{hr & 0xFFFFFFFF:08X})."
            return False
        self.started = True
        return True

    def stop(self):
        if self.started:
            self.started = False
            self._dll.NMCam_Stop()

    def write(self, nv12):
        if self.started:
            self._dll.NMCam_Write(nv12.ctypes.data, nv12.nbytes)

    @property
    def in_use(self):
        return self.started and bool(self._dll.NMCam_InUse())


# ---------- pictures ----------

def blank():
    frame = np.full((H * 3 // 2, W), 128, np.uint8)
    frame[:H] = 16
    return frame


def placeholder(text):
    """A dark picture with a message, as NV12."""
    from PIL import Image, ImageDraw, ImageFont
    image = Image.new("L", (W, H), 24)
    draw = ImageDraw.Draw(image)
    try:
        font = ImageFont.truetype("segoeui.ttf", 64)
    except OSError:
        font = ImageFont.load_default(64)
    draw.text((W // 2, H // 2), text, fill=150, font=font, anchor="mm")
    frame = blank()
    frame[:H] = np.asarray(image)
    return frame


def compose(frame, turn, mirror, canvas):
    """Draws a decoded frame into an NV12 canvas: upright, fitted, with black bars if needed."""
    sideways = turn in (90, 270)
    tw, th = (frame.height, frame.width) if sideways else (frame.width, frame.height)
    scale = min(W / tw, H / th)
    tw, th = int(tw * scale) // 4 * 4, int(th * scale) // 4 * 4
    # Scale before turning, so that the slow part handles fewer pixels.
    small = frame.reformat(th if sideways else tw, tw if sideways else th, "nv12").to_ndarray()
    h = small.shape[0] * 2 // 3
    y, uv = small[:h], small[h:].reshape(h // 2, -1, 2)
    if turn:
        k = {90: -1, 180: 2, 270: 1}[turn]
        y, uv = np.rot90(y, k), np.rot90(uv, k)
    if mirror:
        y, uv = y[:, ::-1], uv[:, ::-1]
    left, top = (W - tw) // 4 * 2, (H - th) // 4 * 2
    if (tw, th) != (W, H):
        canvas[:H] = 16
        canvas[H:] = 128
    canvas[top:top + th, left:left + tw] = y
    canvas[H + top // 2:H + (top + th) // 2, left:left + tw] = uv.reshape(th // 2, tw)


def to_ppm(nv12):
    """A small RGB picture for the window."""
    s = PREVIEW_SCALE
    y = (nv12[:H:s, ::s].astype(np.int32) - 16) * 298
    uv = nv12[H:].reshape(H // 2, W // 2, 2)[::s // 2, ::s // 2].astype(np.int32) - 128
    u, v = uv[..., 0], uv[..., 1]
    rgb = np.stack([y + 459 * v, y - 55 * u - 136 * v, y + 541 * u], axis=-1) >> 8   # BT.709
    return b"P6 %d %d 255 " % (PREVIEW_W, PREVIEW_H) + np.clip(rgb, 0, 255).astype(np.uint8).tobytes()


# ---------- decoding ----------

class VideoPipe:
    """Takes video packets from the network, gives frames to the webcam and the preview."""
    MAX_QUEUE = 12

    def __init__(self, camera, need_key):
        self.camera = camera
        self.need_key = need_key       # called when a fresh key frame is needed
        self.turn, self.mirror = 0, False
        self.clock_offset = None       # phone clock minus ours, microseconds
        self.want_preview = True
        self.message = "Camera off"    # shown on the webcam while there is no video
        self.decoded = 0               # frames, since the start
        self.skipped = 0               # times it had to start over from a key frame
        self.errors = 0
        self.fps = self.mbps = 0.0
        self.delay_ms = None
        self.size = (0, 0)
        self.last_frame = 0.0
        self._preview = None
        self._preview_at = 0.0
        self._queue = collections.deque()
        self._wake = threading.Condition()
        self._stop = False
        self._waiting = True
        self._bytes = self._frames = 0
        self._delays = []
        self._since = time.monotonic()
        self._thread = threading.Thread(target=self._run, daemon=True)

    def start(self):
        self._thread.start()

    def stop(self):
        with self._wake:
            self._stop = True
            self._wake.notify()
        if self._thread.is_alive():
            self._thread.join(2)

    def reset(self):
        """A new connection: forget the old stream."""
        with self._wake:
            self._queue.clear()
            self._waiting = True
        self.clock_offset = None

    def feed(self, data):
        """One type-2 record: flags, u64 capture time, frame."""
        if len(data) < 11:
            return
        _, flags, pts = struct.unpack_from(">BBQ", data)
        key = bool(flags & 1)
        ask = False
        with self._wake:
            if self._waiting and not key:
                return
            self._waiting = False
            if len(self._queue) >= self.MAX_QUEUE:     # decoding cannot keep up
                self._queue.clear()
                self.skipped += 1
                if not key:
                    self._waiting = ask = True
            if not self._waiting:
                self._queue.append((flags, pts, data))
                self._bytes += len(data)
                self._wake.notify()
        if ask:
            self.need_key()

    def take_preview(self):
        picture, self._preview = self._preview, None
        return picture

    @property
    def active(self):
        return time.monotonic() - self.last_frame < 1.0

    def _tick(self):
        now = time.monotonic()
        if now - self._since < 1:
            return
        seconds = now - self._since
        with self._wake:
            frames, size, delays = self._frames, self._bytes, self._delays
            self._frames, self._bytes, self._delays = 0, 0, []
        self._since = now
        self.fps, self.mbps = frames / seconds, size * 8 / seconds / 1e6
        self.delay_ms = sorted(delays)[len(delays) // 2] if delays else None

    def _run(self):
        decoder, codec = None, None
        canvas = blank()
        shown, idle = None, None
        while True:
            with self._wake:
                if not self._queue and not self._stop:
                    self._wake.wait(0.25)
                if self._stop:
                    return
                item = self._queue.popleft() if self._queue else None
            self._tick()
            if item is None:
                if not self.active:
                    if shown != self.message:
                        shown, idle = self.message, placeholder(self.message)
                        self._preview = to_ppm(idle)
                    self.camera.write(idle)
                continue
            flags, pts, data = item
            wanted = "hevc" if flags & 2 else "h264"
            try:
                if codec != wanted:
                    decoder = av.CodecContext.create(wanted, "r")
                    decoder.thread_type = "SLICE"      # frame threading would add delay
                    decoder.flags |= av.codec.context.Flags.low_delay
                    codec = wanted
                frames = decoder.decode(av.Packet(data[10:]))
            except av.error.FFmpegError:
                self.errors += 1
                codec = None
                with self._wake:
                    self._queue.clear()
                    self._waiting = True
                self.need_key()
                continue
            for frame in frames:
                with self._wake:
                    behind = len(self._queue)
                self.size = (frame.width, frame.height)
                if behind <= 4:                        # when late, decode but do not draw
                    compose(frame, self.turn, self.mirror, canvas)
                    self.camera.write(canvas)
                    shown = None
                    now = time.monotonic()
                    if self.want_preview and now - self._preview_at > 0.08:
                        self._preview_at = now
                        self._preview = to_ppm(canvas)
                self.last_frame = time.monotonic()
                self.decoded += 1
                self._frames += 1
                if self.clock_offset is not None:
                    delay = (time.perf_counter_ns() / 1000 + self.clock_offset - pts) / 1000
                    if -50 < delay < 5000:
                        self._delays.append(delay)
