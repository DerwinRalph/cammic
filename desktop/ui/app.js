// CamMic window: asks the Rust side for its state ten times a second and shows it.
const invoke = window.__TAURI__.core.invoke;
const $ = (id) => document.getElementById(id);

// ---------- navigation ----------
for (const item of document.querySelectorAll(".nav-item")) {
  item.addEventListener("click", () => {
    document.querySelectorAll(".nav-item").forEach((n) => n.classList.toggle("selected", n === item));
    document.querySelectorAll(".page").forEach((p) => p.classList.toggle("hidden", p.id !== "page-" + item.dataset.page));
  });
}

let toastTimer;
function toast(text) {
  $("toast").textContent = text;
  $("toast").classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => $("toast").classList.add("hidden"), 5000);
}

// ---------- output device ----------
const NONE = "";
async function loadDevices() {
  const { devices, selected } = await invoke("devices");
  const cable = devices.find((d) => d.toLowerCase().includes("cable input"));
  for (const select of document.querySelectorAll(".device-select")) {
    select.innerHTML = "";
    const none = new Option("None — nothing is played", NONE);
    select.add(none);
    for (const d of devices) select.add(new Option(d, d));
    select.value = devices.includes(selected) ? selected : NONE;
  }
  $("cable-note").classList.toggle("hidden", !!cable);
  if (!selected && cable) setDevice(cable);
  deviceHint();
}

function deviceHint() {
  const name = $("device-home").value;
  let text;
  if (!name) text = "Nothing selected, so the phone's mic is not played anywhere yet";
  else if (/cable|virtual/i.test(name)) text = "Then choose CABLE Output as the microphone in other apps";
  else text = "This is a speaker, so you will just hear the phone. Pick a virtual cable to use it as a mic";
  $("device-hint-home").textContent = text;
}

async function setDevice(name) {
  await invoke("set_device", { name });
  document.querySelectorAll(".device-select").forEach((s) => (s.value = name));
  deviceHint();
}
document.querySelectorAll(".device-select").forEach((s) => s.addEventListener("change", () => setDevice(s.value)));
$("rescan").addEventListener("click", loadDevices);

// ---------- sliders and toggles ----------
function paintSlider(input) {
  const pct = ((input.value - input.min) / (input.max - input.min)) * 100;
  input.style.setProperty("--fill", pct + "%");
}
for (const [id, key] of [["buffer", "buffer_ms"], ["sync", "sync_ms"]]) {
  const input = $(id);
  input.addEventListener("input", () => {
    $(id + "-value").textContent = input.value + " ms";
    paintSlider(input);
  });
  input.addEventListener("change", () => invoke("set_setting", { key, value: Number(input.value) }));
}

for (const b of document.querySelectorAll(".webcam-install")) b.addEventListener("click", () => invoke("install_webcam"));

function videoLine(s) {
  const v = s.video || {};
  if (!s.connected) return "Phone not connected";
  if (v.error) return v.error;
  if (!v.active) return (s.info || {}).cam ? "Starting camera…" : "Camera is off on the phone";
  const h = Math.min(v.width, v.height);
  const parts = [(h >= 2160 ? "4K" : h + "p"), Math.round(v.fps) + " fps", v.mbps.toFixed(1) + " Mbps", ((s.info || {}).codec || "").toUpperCase().replace("H264", "H.264")];
  if (s.stats && s.stats.lens) parts.push("lens " + s.stats.lens);
  if (v.delay_ms != null) parts.push("delay " + Math.round(v.delay_ms) + " ms");
  parts.push((v.gpu ? "GPU" : "CPU") + " " + v.work_ms.toFixed(1) + " ms/frame");
  if (v.skipped) parts.push("falling behind");
  return parts.filter(Boolean).join(" · ");
}

function webcamHint(w, v) {
  if (w.installing) return "Installing — accept the Windows prompt…";
  if (w.state === "missing") return "Install the webcam driver once (Windows asks for permission) to use the phone in Meet, Zoom and OBS";
  if (w.state === "outdated") return "This CamMic has a newer webcam driver. Updating asks for administrator permission once";
  if (!w.on) return "Hidden from other programs";
  if (w.error) return w.error;
  if (v.webcam_in_use) return "In use by another program right now";
  return "Appears as CamMic (Windows Virtual Camera) in Meet, Zoom and OBS";
}

function setWebcam(on) {
  document.querySelectorAll(".webcam-toggle").forEach((t) => (t.checked = on));
  $("webcam-home-label").textContent = $("webcam-cam-label").textContent = on ? "On" : "Off";
}
document.querySelectorAll(".webcam-toggle").forEach((t) =>
  t.addEventListener("change", () => {
    setWebcam(t.checked);
    invoke("set_setting", { key: "webcam", value: t.checked });
  })
);

$("ip-set").addEventListener("click", () => invoke("set_setting", { key: "phone_ip", value: $("ip").value.trim() }));
$("ip").addEventListener("keydown", (e) => e.key === "Enter" && $("ip-set").click());
$("forget").addEventListener("click", () => {
  if (confirm("Forget every paired phone? You will need to pair again.")) invoke("forget_phones");
});

// ---------- connect, disconnect, pair ----------
let paused = false;
for (const id of ["link-btn", "link-btn-2"]) $(id).addEventListener("click", () => invoke(paused ? "reconnect" : "disconnect"));
for (const id of ["pair-btn", "pair-btn-2"]) $(id).addEventListener("click", () => invoke("pair"));
$("pair-yes").addEventListener("click", () => invoke("answer_pair", { ok: true }));
$("pair-no").addEventListener("click", () => invoke("answer_pair", { ok: false }));

// ---------- phone stats ----------
const THERMAL = ["Normal", "Warm", "Warm", "Hot", "Very hot", "Very hot", "Very hot"];
function wifiWord(rssi) {
  return rssi >= -55 ? "Excellent" : rssi >= -67 ? "Good" : rssi >= -75 ? "Fair" : "Weak";
}

function phoneRows(s) {
  const st = s.stats || {};
  const rows = [];
  if (st.battery != null) rows.push(["", "Battery", st.battery + "%" + (st.charging ? ", charging" : "")]);
  if (st.temp) rows.push(["", "Temperature", Math.round(st.temp) + " °C, " + (THERMAL[st.thermal || 0] || "").toLowerCase()]);
  if (st.rssi != null) {
    const extra = [st.band, st.rssi + " dBm", st.link ? st.link + " Mbps" : null].filter(Boolean).join(" · ");
    rows.push(["", "Wi-Fi", wifiWord(st.rssi) + " (" + extra + ")"]);
  }
  rows.push(["", "Network", (s.rtt_ms != null ? Math.round(s.rtt_ms) + " ms ping · " : "") + s.lost + " lost audio packets"]);
  if (st.processing) rows.push(["", "Sound", st.processing + (s.muted ? ", muted" : "")]);
  if (st.fps) rows.push(["", "Camera", Math.round(st.fps) + " fps · " + st.mbps.toFixed(1) + " Mbps" + (st.lens ? " · lens " + st.lens : "")]);
  return rows;
}

function renderPhone(s) {
  const rows = s.connected ? phoneRows(s) : [];
  $("phone-empty").classList.toggle("hidden", rows.length > 0);
  const box = $("phone-rows");
  if (box.childElementCount !== rows.length) {
    box.innerHTML = "";
    for (let i = 0; i < rows.length; i++) {
      const row = document.createElement("div");
      row.className = "row";
      row.innerHTML = '<span class="glyph row-icon" aria-hidden="true"></span><div class="row-text"><div></div></div><span class="stat-value"></span>';
      box.appendChild(row);
    }
  }
  rows.forEach(([icon, name, value], i) => {
    const row = box.children[i];
    row.children[0].textContent = icon;
    row.children[1].firstChild.textContent = name;
    row.children[2].textContent = value;
  });
}

// ---------- the phone's own settings ----------
// Every control with data-remote="area.name" shows that setting and changes it on the phone.
// A change is shown at once and held until the phone reports it back, so the next poll
// (which still carries the old value) does not make the control jump back for a moment.
// If the phone does not take it (say, 60 fps on a lens that cannot), it reverts after a while.
const pending = {};
function setPhone(key, value) {
  pending[key] = { value, until: Date.now() + 2500 };
  invoke("phone_set", { key, value });
}
function held(key, remoteValue) {
  const p = pending[key];
  if (!p) return remoteValue;
  const same = typeof remoteValue === "number" ? Math.abs(remoteValue - p.value) < 1e-3 : remoteValue === p.value;
  if (same || Date.now() > p.until) {
    delete pending[key];
    return remoteValue;
  }
  return p.value;
}
let lastRemote = null;

for (const el of document.querySelectorAll("[data-remote]")) {
  const key = el.dataset.remote;
  const read = () =>
    el.type === "checkbox" ? el.checked : "number" in el.dataset ? Number(el.value) : "bool" in el.dataset ? el.value === "true" : el.type === "range" ? Number(el.value) : el.value;
  el.addEventListener(el.type === "range" ? "change" : "change", () => setPhone(key, read()));
  if (el.type === "range") {
    el.addEventListener("input", () => paintSlider(el));
    el.addEventListener("pointerup", () => setTimeout(() => el.blur(), 0));
  }
}
$("r-mic-gain").addEventListener("input", () => ($("gain-value").textContent = $("r-mic-gain").value + " dB"));

// zoom moves by a constant factor per step, like the phone's slider
function zoomFromSlider(r) {
  const z0 = Math.log(r.zoom_min), z1 = Math.log(r.zoom_max);
  return Math.exp(z0 + ($("r-cam-zoom").value / 1000) * (z1 - z0));
}
$("r-cam-zoom").addEventListener("input", () => {
  if (!lastRemote) return;
  $("zoom-value").textContent = zoomFromSlider(lastRemote.cam).toFixed(1) + "x";
  paintSlider($("r-cam-zoom"));
  setPhone("cam.zoom", zoomFromSlider(lastRemote.cam));
});

function fillOptions(select, options) {
  const sig = JSON.stringify(options);
  if (select.dataset.sig === sig) return;
  select.dataset.sig = sig;
  select.innerHTML = "";
  for (const [value, label] of options) select.add(new Option(label, String(value)));
}

function show(el, value) {
  if (document.activeElement === el && el.type === "range") return; // the user is dragging it
  if (el.type === "checkbox") el.checked = !!value;
  else el.value = String(value);
  if (el.type === "range") paintSlider(el);
}

function renderRemote(s) {
  const r = s.remote && s.remote.mic ? s.remote : null;
  lastRemote = r;
  document.querySelectorAll("[data-needs-phone]").forEach((e) => e.classList.toggle("off", !r));
  document.querySelectorAll(".phone-needed").forEach((e) => e.classList.toggle("hidden", !!r));
  if (!r) return;
  const { mic, cam } = r;
  fillOptions($("r-mic-mic"), mic.mics.map((m) => [m.key, m.label]));
  fillOptions($("r-cam-height"), cam.heights.map((h) => [h, h >= 2160 ? "4K (2160p)" : h + "p"]));
  fillOptions($("r-cam-fps"), cam.fps_options.map((f) => [f, f + " fps"]));
  fillOptions($("r-cam-bitrate"), cam.bitrates.map((b) => [b, b === 0 ? "Automatic" : b + " Mbps"]));
  for (const el of document.querySelectorAll("[data-remote]")) {
    const [area, name] = el.dataset.remote.split(".");
    const value = r[area][name];
    if (value !== undefined) show(el, held(el.dataset.remote, value));
  }
  // the number follows the held value too, and is left alone while the slider is being dragged
  if (document.activeElement !== $("r-mic-gain")) $("gain-value").textContent = Math.round(held("mic.gain_db", mic.gain_db)) + " dB";
  $("r-mic-gain").disabled = mic.auto_level;
  $("gain-row").classList.toggle("dim", mic.auto_level);
  // with Auto level on, the slider follows the gain it chooses (live, five times a second)
  if (mic.auto_level && s.auto_gain != null) {
    const g = Math.max(mic.gain_min, Math.min(mic.gain_max, s.auto_gain));
    $("r-mic-gain").value = Math.round(g);
    paintSlider($("r-mic-gain"));
    $("gain-value").textContent = "Auto " + (g > 0 ? "+" : "") + Math.round(g) + " dB";
  }
  $("cam-error").textContent = !cam.permission ? "Allow the camera in CamMic on the phone first" : cam.error || "";
  $("torch-row").classList.toggle("hidden", !cam.has_torch);
  renderManual(s, cam);

  // lens buttons
  const box = $("lens-buttons");
  if (box.dataset.sig !== JSON.stringify(cam.lenses)) {
    box.dataset.sig = JSON.stringify(cam.lenses);
    box.innerHTML = "";
    for (const label of cam.lenses) {
      const b = document.createElement("button");
      b.className = "btn";
      b.textContent = label;
      b.addEventListener("click", () => setPhone("cam.lens", label));
      box.appendChild(b);
    }
  }
  const lens = held("cam.lens", cam.lens);
  for (const b of box.children) b.classList.toggle("selected", b.textContent === lens);

  // mute
  const muted = held("mic.muted", mic.muted);
  for (const b of document.querySelectorAll(".mute-btn")) {
    b.classList.toggle("muted", muted);
    b.querySelector(".mute-text").textContent = muted ? "Unmute" : "Mute";
    b.querySelector(".glyph").textContent = muted ? "\uE74F" : "\uE720";
  }

  // zoom
  const zoomable = cam.zoom_max > cam.zoom_min;
  $("zoom-row").classList.toggle("hidden", !zoomable);
  if (zoomable && document.activeElement !== $("r-cam-zoom")) {
    const z0 = Math.log(cam.zoom_min), z1 = Math.log(cam.zoom_max);
    const zoom = held("cam.zoom", cam.zoom);
    $("r-cam-zoom").value = Math.round(((Math.log(zoom) - z0) / (z1 - z0)) * 1000);
    paintSlider($("r-cam-zoom"));
    $("zoom-value").textContent = zoom.toFixed(1) + "x";
  }
}

$("reinstall").addEventListener("click", () => invoke("install_webcam"));

// ---------- camera tabs ----------
for (const tab of document.querySelectorAll(".tab")) {
  tab.addEventListener("click", () => {
    document.querySelectorAll(".tab").forEach((t) => {
      t.classList.toggle("selected", t === tab);
      t.setAttribute("aria-selected", t === tab);
    });
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.toggle("hidden", p.dataset.panel !== tab.dataset.tab));
  });
}

// ---------- double-click (or double-tap) a slider to put it back to its usual value ----------
function resetSlider(id) {
  const c = lastRemote && lastRemote.cam;
  switch (id) {
    case "buffer":
    case "sync": {
      const v = id === "buffer" ? 40 : 0;
      $(id).value = v;
      $(id + "-value").textContent = v + " ms";
      paintSlider($(id));
      invoke("set_setting", { key: id === "buffer" ? "buffer_ms" : "sync_ms", value: v });
      break;
    }
    case "r-mic-gain":
      if (lastRemote && !lastRemote.mic.auto_level) setPhone("mic.gain_db", 0);
      break;
    case "r-cam-zoom": if (c) setPhone("cam.zoom", Math.max(c.zoom_min, Math.min(c.zoom_max, 1))); break;
    case "r-cam-iso": if (c) setPhone("cam.iso", Math.max(c.iso_min, Math.min(c.iso_max, 400))); break;
    case "r-cam-shutter": if (c) setPhone("cam.shutter", Math.round(1e9 / (2 * c.fps))); break;
    case "r-cam-ev": setPhone("cam.ev", 0); break;
    case "r-cam-focusd": setPhone("cam.focus", -1); break;
  }
  $(id).blur(); // so the next poll shows the new value
}
for (const id of ["buffer", "sync", "r-mic-gain", "r-cam-zoom", "r-cam-iso", "r-cam-shutter", "r-cam-ev", "r-cam-focusd"]) {
  $(id).addEventListener("dblclick", () => resetSlider(id));
  $(id).title = "Double-click to reset";
}

// ---------- manual camera controls ----------
// ISO and shutter move by a constant factor per step; focus is in diopters (1 / metres).
const logPos = (v, lo, hi) => Math.round(((Math.log(v) - Math.log(lo)) / (Math.log(hi) - Math.log(lo))) * 1000);
const logVal = (pos, lo, hi) => Math.exp(Math.log(lo) + (pos / 1000) * (Math.log(hi) - Math.log(lo)));
const shutterText = (ns) => (ns >= 250e6 ? (ns / 1e9).toFixed(1) + " s" : "1/" + Math.round(1e9 / ns) + " s");
const focusText = (d) => (d <= 0.01 ? "Infinity" : d < 1 ? (1 / d).toFixed(1) + " m" : Math.round(100 / d) + " cm");
$("r-cam-iso").addEventListener("input", () => {
  const c = lastRemote.cam, v = Math.round(logVal($("r-cam-iso").value, c.iso_min, c.iso_max));
  $("r-cam-iso-value").textContent = v;
  paintSlider($("r-cam-iso"));
  setPhone("cam.iso", v);
});
$("r-cam-shutter").addEventListener("input", () => {
  const c = lastRemote.cam, v = Math.round(logVal($("r-cam-shutter").value, c.shutter_min, c.shutter_max));
  $("r-cam-shutter-value").textContent = shutterText(v);
  paintSlider($("r-cam-shutter"));
  setPhone("cam.shutter", v);
});
$("r-cam-ev").addEventListener("input", () => {
  $("r-cam-ev-value").textContent = (($("r-cam-ev").value * lastRemote.cam.ev_step) >= 0 ? "+" : "") + ($("r-cam-ev").value * lastRemote.cam.ev_step).toFixed(1) + " EV";
});
$("r-cam-mfocus").addEventListener("change", () => {
  const live = (lastRemote && lastRemote.focusLive) || 0;
  setPhone("cam.focus", $("r-cam-mfocus").checked ? live : -1);
});
$("r-cam-focusd").addEventListener("input", () => {
  const c = lastRemote.cam, d = ($("r-cam-focusd").value / 1000) * c.focus_max;
  $("r-cam-focusd-value").textContent = focusText(d);
  paintSlider($("r-cam-focusd"));
  setPhone("cam.focus", d);
});

function renderManual(s, cam) {
  const has = (k) => cam[k] !== undefined;
  const manual = held("cam.manual", cam.manual);
  const st = s.stats || {};
  $("r-cam-manual-row").classList.toggle("hidden", !cam.manual_supported);
  $("r-cam-manual-hint").textContent = manual ? "ISO and shutter speed are yours" :
    st.iso ? "Automatic now: ISO " + st.iso + ", " + shutterText(st.shutter) : "Set ISO and shutter speed yourself";
  for (const id of ["r-cam-iso-row", "r-cam-shutter-row"]) $(id).classList.toggle("hidden", !manual);
  if (manual && has("iso")) {
    const iso = held("cam.iso", cam.iso), sh = held("cam.shutter", cam.shutter);
    if (document.activeElement !== $("r-cam-iso")) {
      $("r-cam-iso").value = logPos(iso, cam.iso_min, cam.iso_max);
      $("r-cam-iso-value").textContent = iso;
      paintSlider($("r-cam-iso"));
    }
    if (document.activeElement !== $("r-cam-shutter")) {
      $("r-cam-shutter").value = logPos(Math.min(sh, cam.shutter_max), cam.shutter_min, cam.shutter_max);
      $("r-cam-shutter-value").textContent = shutterText(sh);
      paintSlider($("r-cam-shutter"));
    }
  }
  // brightness: only while exposure is automatic
  const evUsable = !manual && cam.ev_max > cam.ev_min;
  $("r-cam-ev-row").classList.toggle("hidden", !evUsable);
  if (evUsable) {
    $("r-cam-ev").min = cam.ev_min;
    $("r-cam-ev").max = cam.ev_max;
    if (document.activeElement !== $("r-cam-ev")) {
      const ev = held("cam.ev", cam.ev) * cam.ev_step;
      $("r-cam-ev-value").textContent = (ev >= 0 ? "+" : "") + ev.toFixed(1) + " EV";
    }
  }
  fillOptions($("r-cam-wb"), (cam.wbs || []).map((w) => [w.id, w.label]));
  $("r-cam-wb-row").classList.toggle("hidden", !cam.wbs || cam.wbs.length < 2);
  // focus
  // focus_max is for the lens in use; focus_any says whether any lens of this camera focuses
  const canFocus = cam.focus_max > 0;
  const anyFocus = canFocus || cam.focus_any;
  const focus = Math.min(held("cam.focus", cam.focus), cam.focus_max);
  lastRemote.focusLive = st.focus || 0;
  $("r-cam-mfocus-row").classList.toggle("hidden", !anyFocus);
  $("r-cam-mfocus").disabled = !canFocus;
  $("r-cam-mfocus-hint").textContent = canFocus ? "Keep focus at a fixed distance" : "Not supported for the selected lens";
  $("r-cam-focusd-row").classList.toggle("hidden", !canFocus || focus < 0);
  if (document.activeElement !== $("r-cam-mfocus")) $("r-cam-mfocus").checked = canFocus && focus >= 0;
  if (canFocus && focus >= 0 && document.activeElement !== $("r-cam-focusd")) {
    $("r-cam-focusd").value = Math.round((focus / cam.focus_max) * 1000);
    $("r-cam-focusd-value").textContent = focusText(focus);
    paintSlider($("r-cam-focusd"));
  }
}

for (const id of ["mute-btn", "mute-btn-2"])
  $(id).addEventListener("click", () => lastRemote && setPhone("mic.muted", !held("mic.muted", lastRemote.mic.muted)));

// ---------- sample recording ----------
$("sample-btn").addEventListener("click", () => invoke("record_sample", { seconds: 15 }));
$("sample-open").addEventListener("click", () => invoke("open_samples"));
function renderSample(rec) {
  if (!rec) return;
  $("sample-btn").disabled = rec.recording;
  $("sample-btn").textContent = rec.recording ? "Recording… " + rec.left + " s" : "Record 15 s";
  if (rec.saved) toast("Saved " + rec.saved);
}

// ---------- right-click ----------
// No browser menu (Back, Reload, Inspect…): this is an app. Text boxes keep copy and paste;
// the camera picture gets its own menu.
const menu = $("preview-menu");
document.addEventListener("contextmenu", (e) => {
  const inText = e.target.closest("input.text");
  if (inText) return;
  e.preventDefault();
  const picture = e.target.closest(".preview");
  if (!picture || $("preview-img").classList.contains("hidden")) return menu.classList.add("hidden");
  menu.classList.remove("hidden");
  const x = Math.min(e.clientX, innerWidth - menu.offsetWidth - 8);
  const y = Math.min(e.clientY, innerHeight - menu.offsetHeight - 8);
  menu.style.left = x + "px";
  menu.style.top = y + "px";
});
document.addEventListener("click", (e) => { if (!menu.contains(e.target)) menu.classList.add("hidden"); });
document.addEventListener("keydown", (e) => { if (e.key === "Escape") menu.classList.add("hidden"); });
async function snapshot(copy) {
  menu.classList.add("hidden");
  try {
    toast(await invoke("snapshot", { copy }));
  } catch (e) {
    toast(String(e));
  }
}
$("snap-save").addEventListener("click", () => snapshot(false));
$("snap-copy").addEventListener("click", () => snapshot(true));
// keyboard shortcuts a browser would otherwise handle (reload, find, print, zoom)
document.addEventListener("keydown", (e) => {
  if (e.key === "F5" || (e.ctrlKey && ["r", "f", "p", "g", "j", "u", "+", "-", "=", "0"].includes(e.key.toLowerCase()))) e.preventDefault();
});

// ---------- the poll ----------
let shownLevel = 0;
let settingsLoaded = false;

function render(s) {
  paused = s.paused;
  $("dot").className = "dot " + s.state;
  $("state-text").textContent = s.connected ? s.phone_name : s.text;
  $("nav-name").textContent = s.connected ? s.phone_name : "CamMic";
  $("nav-sub").textContent = s.connected
    ? "Connected" + (s.stats && s.stats.battery != null ? " · " + s.stats.battery + "%" + (s.stats.charging ? " charging" : "") : "")
    : s.text;

  const info = s.info || {};
  const detail = [];
  if (s.connected) {
    detail.push(s.text.split(" · ")[1] || "");
    if (s.output_error) detail.push("Could not play into that device: " + s.output_error);
  } else if (s.paused) {
    detail.push("Press Connect to use the phone again.");
  } else if (s.state === "pair") {
    detail.push("Press Pair and check the code matches the phone.");
  } else if (s.state === "wait") {
    detail.push("Open CamMic on the phone and press Start.\nBoth need to be on the same Wi-Fi.");
  }
  $("hero-detail").textContent = detail.join("\n");

  const canPair = s.state === "pair" && !s.pairing;
  for (const id of ["pair-btn", "pair-btn-2"]) $(id).classList.toggle("hidden", !canPair);
  for (const id of ["link-btn", "link-btn-2"]) $(id).textContent = s.paused ? "Connect" : "Disconnect";
  $("conn-title").textContent = s.connected ? "Connected to " + s.phone_name + " (" + s.phone_ip + ")" : s.text;

  // level: fast attack, slow fall, on a dB scale
  const db = s.level > 1e-4 ? 20 * Math.log10(s.level) : -80;
  shownLevel = Math.max(Math.min(1, Math.max(0, (db + 60) / 60)), shownLevel - 0.04);
  for (const id of ["meter-home", "meter-mic"]) {
    $(id).style.width = shownLevel * 100 + "%";
    $(id).classList.toggle("clip", s.level > 0.98);
  }
  $("mic-state").textContent = !s.connected ? "Not connected" : info.mic === false ? "Off on the phone" : s.muted ? "Muted on the phone" : "Buffered " + s.buffered_ms + " ms";

  // pairing dialog
  $("pair-dialog").classList.toggle("hidden", !s.pair_code);
  if (s.pair_code) {
    $("pair-code").textContent = s.pair_code.code.slice(0, 3) + " " + s.pair_code.code.slice(3);
    $("pair-name").textContent = s.pair_code.name;
  }
  if (s.pair_result) toast(s.pair_result);

  const set = s.settings;
  if (!settingsLoaded) {
    settingsLoaded = true;
    for (const [id, key] of [["buffer", "buffer_ms"], ["sync", "sync_ms"]]) {
      $(id).value = set[key];
      $(id + "-value").textContent = set[key] + " ms";
      paintSlider($(id));
    }
    $("ip").value = set.phone_ip || "";
    setWebcam(set.webcam !== false);
  }
  $("paired-list").textContent = (set.paired_phones || []).join(", ") || "None";

  // camera and webcam
  const w = s.webcam || {};
  const v = s.video || {};
  for (const b of document.querySelectorAll(".webcam-install")) {
    b.classList.toggle("hidden", w.state === "ok" || w.installing);
    b.textContent = w.state === "missing" ? "Install driver" : "Update driver";
  }
  for (const h of document.querySelectorAll(".webcam-hint")) h.textContent = webcamHint(w, v);
  if (w.result) toast(w.result || "Webcam driver installed");
  if (w.result === "") toast("Webcam driver installed");
  const line = videoLine(s);
  $("video-line").textContent = line;
  for (const id of ["preview-badge", "preview-cam-badge"]) {
    $(id).textContent = line;
    $(id).classList.toggle("hidden", !v.active);
  }
  $("preview-cam-text").textContent = v.active ? "" : line;
  $("preview-text").textContent = v.active ? "" : line;
  renderPhone(s);
  renderRemote(s);
  renderSample(s.sample);
  $("mute-btn").classList.toggle("hidden", !lastRemote);
  $("driver-state").textContent = w.installing ? "Installing…" : w.state === "ok" ? "Installed and up to date" : w.state === "missing" ? "Not installed" : "An older version is installed";
}

// the camera picture, about fifteen times a second while the window is shown
async function pollPreview() {
  try {
    const url = await invoke("preview", { visible: !document.hidden });
    if (url) {
      for (const id of ["preview-img", "preview-cam-img"]) {
        $(id).src = url;
        $(id).classList.remove("hidden");
      }
      $("preview-glyph").classList.add("hidden");
    }
  } catch (e) {
    console.error(e);
  }
  setTimeout(pollPreview, document.hidden ? 500 : 66);
}

async function poll() {
  try {
    render(await invoke("status"));
  } catch (e) {
    console.error(e);
  }
  setTimeout(poll, 100);
}

loadDevices();
poll();
pollPreview();
// the webcam may need a retry (driver busy, just installed)
setInterval(() => invoke("retry_webcam"), 5000);
