"""Opens the virtual camera in a real browser through getUserMedia, as video-call sites do.

Usage: python test_browser.py PATH_TO_DLL PATH_TO_BROWSER_EXE      (Chrome or Edge)
Uses a throwaway browser profile. Needs numpy.
"""
import ctypes
import http.server
import json
import subprocess
import sys
import tempfile
import threading
import time

DLL, BROWSER = sys.argv[1:3]
PAGE = b"""<!doctype html><video id=v autoplay muted playsinline></video><script>
const post = o => fetch('/result', {method: 'POST', body: JSON.stringify(o)});
(async () => { try {
  (await navigator.mediaDevices.getUserMedia({video: true})).getTracks().forEach(t => t.stop());
  const all = (await navigator.mediaDevices.enumerateDevices()).filter(d => d.kind === 'videoinput');
  const cam = all.find(d => d.label.includes('CamMic'));
  if (!cam) return post({error: 'not listed', cameras: all.map(d => d.label)});
  const out = {cameras: all.map(d => d.label), modes: []};
  for (const [w, h, f] of [[1920, 1080, 30], [1280, 720, 30], [1920, 1080, 60]]) {
    const s = await navigator.mediaDevices.getUserMedia({video: {deviceId: {exact: cam.deviceId}, width: w, height: h, frameRate: f}});
    v.srcObject = s; await v.play();
    await new Promise(r => setTimeout(r, 1000));
    // Count frames received, not frames painted: a hidden browser does not paint them all.
    const reader = new MediaStreamTrackProcessor({track: s.getVideoTracks()[0], maxBufferSize: 30}).readable.getReader();
    let n = 0, stamps = [];
    const t = performance.now();
    while (performance.now() - t < 3000) { const {value} = await reader.read(); stamps.push(value.timestamp); value.close(); n++; }
    const fps = n * 1000 / (performance.now() - t);
    reader.cancel();
    const c = document.createElement('canvas'); c.width = v.videoWidth; c.height = v.videoHeight;
    const g = c.getContext('2d'); g.drawImage(v, 0, 0);
    const px = [1, 3, 5, 7, 9, 11, 13, 15].map(i => [...g.getImageData(c.width * i / 16, c.height / 2, 1, 1).data].slice(0, 3));
    out.modes.push({want: [w, h, f], got: [v.videoWidth, v.videoHeight], fps, px, settings: s.getVideoTracks()[0].getSettings().frameRate,
      gaps: stamps.slice(1).map((x, i) => Math.round((x - stamps[i]) / 1000)).slice(20, 44), backwards: stamps.filter((x, i) => i && x <= stamps[i - 1]).length});
    s.getTracks().forEach(t => t.stop());
    await new Promise(r => setTimeout(r, 500));
  }
  post(out);
} catch (e) { post({error: String(e)}); } })();
</script>"""
done, result = threading.Event(), {}


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/html")
        self.end_headers()
        self.wfile.write(PAGE)

    def do_POST(self):
        result.update(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(204)
        self.end_headers()
        done.set()

    def log_message(self, *args):
        pass


server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
threading.Thread(target=server.serve_forever, daemon=True).start()
cam = ctypes.WinDLL(DLL)
cam.NMCam_Start.restype = ctypes.c_long
assert cam.NMCam_Start() == 0
time.sleep(1)
with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as profile:
    b = subprocess.Popen([BROWSER, "--headless=new", f"--user-data-dir={profile}", "--no-first-run",
                          "--use-fake-ui-for-media-stream", "--autoplay-policy=no-user-gesture-required",
                          f"http://127.0.0.1:{server.server_port}/"],
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    done.wait(60)
    subprocess.run(["taskkill", "/pid", str(b.pid), "/t", "/f"], capture_output=True)
    time.sleep(1)
cam.NMCam_Stop()
print(json.dumps(result, indent=1)[:2500] if result.get("error") else result.get("cameras", "NO ANSWER from the browser"))
ok = len(result.get("modes", [])) == 3
for m in result.get("modes", []):
    # the bars, in order: white yellow cyan green magenta red blue black
    expect = [(1, 1, 1), (1, 1, 0), (0, 1, 1), (0, 1, 0), (1, 0, 1), (1, 0, 0), (0, 0, 1), (0, 0, 0)]
    wrong = sum(any((v > 128) != bool(e) for v, e in zip(px, ex)) for px, ex in zip(m["px"], expect))
    good = m["got"] == m["want"][:2] and abs(m["fps"] - m["want"][2]) < m["want"][2] * 0.1 and wrong <= 1 and not m["backwards"]
    ok &= good
    print("PASS" if good else "FAIL", m["want"], "->", m["got"], f"{m['fps']:.1f} fps, wrong colours: {wrong}, browser says {m['settings']}", "" if good else m["gaps"])
sys.exit(not ok)
