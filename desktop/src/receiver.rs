//! Finds the phone, keeps an encrypted session open and plays its microphone.
//! The protocol is described at the top of pc/network_mic.py and in secure.rs.

use crate::audio::Player;
use crate::config::{self, log};
use crate::secure::{self, Session};
use crate::video::Video;
use crate::webcam::{self, Webcam};
use base64::Engine;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub const PORT: u16 = 50555;
const PAIR_SECONDS: u64 = 75;
const B64: base64::engine::GeneralPurpose = base64::engine::general_purpose::STANDARD;

#[derive(Default)]
struct State {
    phone: Option<(String, String)>, // ip, phone id: the last one that answered
    found_at: Option<Instant>,
    phone_name: String,
    refused: String,
    pairing: bool,
    pair_code: Option<(String, String)>, // code, phone name: waiting for the user
    pair_answer: Option<Sender<bool>>,
    pair_result: Option<String>,
    paused: bool,
    info: Value,
    stats: Value,
    settings: Value, // the phone's own settings, which the window can change
    recording: Option<(Vec<i16>, usize, String)>, // samples so far, how many wanted, mic mode
    sample_saved: Option<String>,
    auto_gain: Option<f64>, // Auto level's current gain on the phone
    rtt_ms: Option<f64>,
    best_rtt: Option<i64>,
    last_audio: Option<Instant>,
    muted: bool,
    last_seq: Option<u32>,
    lost: u64,
    level: f32,
    session_ip: String,
}

pub struct Receiver {
    pub cfg: Mutex<Value>,
    st: Mutex<State>,
    session: Mutex<Option<Arc<Session>>>,
    pub player: Player,
    pub video: Arc<Video>,
    pub webcam: Arc<Webcam>,
    webcam_job: Mutex<Option<String>>, // result of the last install, for the window
    installing: AtomicBool,
    stop: AtomicBool,
    epoch: Instant,
}

fn micros(since: Instant) -> i64 {
    since.elapsed().as_micros() as i64
}

impl Receiver {
    pub fn start(cfg: Value) -> Arc<Self> {
        let epoch = Instant::now();
        let webcam = Arc::new(Webcam::default());
        let rx = Arc::new_cyclic(|me: &std::sync::Weak<Receiver>| {
            let me = me.clone();
            Receiver {
                cfg: Mutex::new(cfg),
                st: Mutex::new(State::default()),
                session: Mutex::new(None),
                player: Player::new(),
                video: Video::start(webcam.clone(), epoch, move || {
                    if let Some(rx) = me.upgrade() {
                        rx.send(json!({"t": "key"}));
                    }
                }),
                webcam,
                webcam_job: Mutex::new(None),
                installing: AtomicBool::new(false),
                stop: AtomicBool::new(false),
                epoch,
            }
        });
        // not on the main thread: the webcam uses COM in a mode the window cannot share
        let me = rx.clone();
        std::thread::spawn(move || me.apply_webcam());
        rx.apply_audio_settings();
        let device = rx.cfg.lock().unwrap()["device"].as_str().unwrap_or("").to_string();
        rx.open_device(&device);
        for (name, f) in [
            ("net", Receiver::net_loop as fn(&Arc<Receiver>)),
            ("discover", Receiver::discover_loop),
            ("link", Receiver::link_loop),
        ] {
            let me = rx.clone();
            std::thread::Builder::new().name(name.into()).spawn(move || f(&me)).expect("thread");
        }
        rx
    }

    pub fn shutdown(&self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(s) = self.session.lock().unwrap().as_ref() {
            s.close();
        }
        self.player.open(None);
        self.video.stop();
        self.webcam.stop();
    }

    // ---------- webcam ----------

    /// Shows or hides the webcam to match the setting. Retried by the window's poll.
    pub fn apply_webcam(&self) {
        let want = self.setting("webcam").as_bool().unwrap_or(true);
        if !want {
            self.webcam.stop();
        } else if !self.webcam.started() && !self.installing.load(Ordering::Relaxed) && webcam::registered().is_some() {
            if !self.webcam.start() {
                log(&self.webcam.error());
            }
        }
    }

    /// Installs or updates the webcam driver: Windows asks for administrator rights.
    pub fn install_webcam(self: &Arc<Self>) {
        if self.installing.swap(true, Ordering::Relaxed) {
            return;
        }
        let me = self.clone();
        std::thread::spawn(move || {
            me.webcam.unload();
            let ok = webcam::ask_install();
            *me.webcam_job.lock().unwrap() = Some(if ok { String::new() } else { "The webcam driver was not installed.".into() });
            me.installing.store(false, Ordering::Relaxed);
            me.apply_webcam();
        });
    }

    fn webcam_status(&self) -> Value {
        let state = webcam::state();
        json!({
            "state": state,
            "on": self.setting("webcam").as_bool().unwrap_or(true),
            "started": self.webcam.started(),
            "error": self.webcam.error(),
            "installing": self.installing.load(Ordering::Relaxed),
            "result": self.webcam_job.lock().unwrap().take(),
        })
    }

    // ---------- settings ----------

    pub fn setting(&self, key: &str) -> Value {
        self.cfg.lock().unwrap()[key].clone()
    }

    pub fn set_setting(&self, key: &str, value: Value) {
        {
            let mut cfg = self.cfg.lock().unwrap();
            cfg[key] = value;
            config::save(&cfg);
        }
        match key {
            "buffer_ms" | "sync_ms" => self.apply_audio_settings(),
            "phone_ip" => self.st.lock().unwrap().phone = None,
            "webcam" => self.apply_webcam(),
            _ => {}
        }
    }

    fn apply_audio_settings(&self) {
        let cfg = self.cfg.lock().unwrap();
        let ms = cfg["buffer_ms"].as_u64().unwrap_or(40) + cfg["sync_ms"].as_u64().unwrap_or(0);
        self.player.set_target_ms(ms as usize);
    }

    pub fn open_device(&self, name: &str) {
        self.player.open(if name.is_empty() { None } else { Some(name.to_string()) });
    }

    // ---------- what the window shows ----------

    pub fn connected(&self) -> bool {
        self.session.lock().unwrap().is_some()
    }

    fn state_text(&self) -> (&'static str, String) {
        let st = self.st.lock().unwrap();
        let cfg = self.cfg.lock().unwrap();
        if self.connected() {
            let mic = st.info.get("mic").and_then(Value::as_bool).unwrap_or(true);
            let mut on = vec![];
            if mic {
                on.push(if st.muted { "muted" } else { "mic on" });
            }
            if st.info.get("cam").and_then(Value::as_bool).unwrap_or(false) {
                on.push("camera on");
            }
            let what = if on.is_empty() { "mic and camera off".to_string() } else { on.join(", ") };
            let state = if mic && st.muted { "muted" } else { "ok" };
            return (state, format!("Connected to {} · {}", nice(&st.phone_name), what));
        }
        if st.paused {
            return ("wait", "Disconnected".into());
        }
        if st.pairing {
            return ("wait", "Pairing — compare the code on both screens".into());
        }
        if let (Some((_, id)), Some(at)) = (&st.phone, st.found_at) {
            if at.elapsed() < Duration::from_secs(5) {
                if cfg["phones"].get(id).is_none() || st.refused == "unpaired" {
                    return ("pair", format!("Found {} — not paired yet", nice(&st.phone_name)));
                }
                if st.refused == "busy" {
                    return ("bad", "The phone is streaming to another PC".into());
                }
                if !st.refused.is_empty() {
                    return ("bad", format!("Could not connect: {}", st.refused));
                }
                return ("wait", "Connecting…".into());
            }
        }
        ("wait", "Looking for your phone…".into())
    }

    pub fn status(&self) -> Value {
        let (state, text) = self.state_text();
        // before taking the locks below: these lock the settings themselves
        let (video, webcam) = (self.video.stats(), self.webcam_status());
        let mut st = self.st.lock().unwrap();
        let fresh = st.last_audio.map(|t| t.elapsed() < Duration::from_secs(1)).unwrap_or(false);
        let cfg = self.cfg.lock().unwrap();
        json!({
            "state": state,
            "text": text,
            "connected": self.connected(),
            "paused": st.paused,
            "phone": st.phone.as_ref().map(|p| json!({"ip": p.0, "name": nice(&st.phone_name),
                "paired": cfg["phones"].get(&p.1).is_some()})),
            "phone_name": nice(&st.phone_name),
            "phone_ip": st.session_ip,
            "pairing": st.pairing,
            "pair_code": st.pair_code.as_ref().map(|c| json!({"code": c.0, "name": c.1})),
            "pair_result": st.pair_result.take(),
            "level": if state == "ok" && fresh { st.level } else { 0.0 },
            "muted": st.muted,
            "lost": st.lost,
            "buffered_ms": self.player.buffered_ms(),
            "rtt_ms": st.rtt_ms,
            "info": st.info,
            "stats": st.stats,
            "remote": st.settings,
            "auto_gain": st.auto_gain,
            "sample": {
                "recording": st.recording.is_some(),
                "left": st.recording.as_ref().map(|(r, want, _)| (want.saturating_sub(r.len()) / crate::audio::RATE) + 1).unwrap_or(0),
                "saved": st.sample_saved.take(),
            },
            "output_error": *self.player.error.lock().unwrap(),
            "video": video,
            "webcam": webcam,
            "settings": {
                "device": cfg["device"], "buffer_ms": cfg["buffer_ms"], "sync_ms": cfg["sync_ms"],
                "phone_ip": cfg["phone_ip"], "webcam": cfg["webcam"],
                "paired_phones": cfg["phones"].as_object().map(|o| o.values().filter_map(|p| p["name"].as_str()).map(nice).collect::<Vec<_>>()),
            },
        })
    }

    // ---------- user actions ----------

    /// Records what arrives from the phone, before anything on this PC touches it.
    pub fn record_sample(&self, seconds: usize) {
        let mut st = self.st.lock().unwrap();
        let mode = st.settings["mic"]["processing"].as_str().unwrap_or("Mic").to_string();
        let label = match mode.as_str() {
            "CLEAN" | "VOICE" | "DISTANCE" => "Noise removal",
            "RAW" => "Natural",
            m => m,
        }
        .to_string();
        st.recording = Some((Vec::new(), seconds * crate::audio::RATE, label));
    }

    /// Whether the phone's mic is muted, as far as its settings say.
    pub fn phone_muted(&self) -> Option<bool> {
        self.st.lock().unwrap().settings["mic"]["muted"].as_bool()
    }

    pub fn paused(&self) -> bool {
        self.st.lock().unwrap().paused
    }

    pub fn disconnect(&self) {
        self.st.lock().unwrap().paused = true;
        if let Some(s) = self.session.lock().unwrap().as_ref() {
            s.close();
        }
    }

    pub fn reconnect(&self) {
        self.st.lock().unwrap().paused = false;
    }

    pub fn forget_phones(&self) {
        self.set_setting("phones", json!({}));
        self.disconnect();
        self.reconnect();
    }

    pub fn send(&self, message: Value) {
        let session = self.session.lock().unwrap().clone();
        if let Some(s) = session {
            let mut data = vec![0u8];
            data.extend_from_slice(message.to_string().as_bytes());
            let _ = s.send(&data);
        }
    }

    /// Pairs with the phone that was found, on its own thread; the code goes to the window.
    pub fn pair(self: &Arc<Self>) {
        let me = self.clone();
        std::thread::spawn(move || {
            let phone = {
                let mut st = me.st.lock().unwrap();
                if st.pairing {
                    return;
                }
                st.pairing = true;
                st.phone.clone()
            };
            let result = me.pair_with(phone);
            let mut st = me.st.lock().unwrap();
            st.pairing = false;
            st.pair_code = None;
            st.pair_answer = None;
            st.pair_result = match result {
                Ok(()) => {
                    st.refused.clear();
                    None
                }
                Err(secure::Error::Denied(_)) => Some("Pairing was declined.".into()),
                Err(e) => Some(format!("Pairing failed: {e}")),
            };
        });
    }

    fn pair_with(self: &Arc<Self>, phone: Option<(String, String)>) -> secure::Result<()> {
        let (ip, _) = phone.ok_or(secure::Error::Bad("no phone found"))?;
        let mut s = dial(&ip)?;
        s.set_read_timeout(Some(Duration::from_secs(10)))?;
        let pc_id = self.setting("pc_id").as_str().unwrap_or("").to_string();
        let pc_name = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "PC".into());
        let me = self.clone();
        let stream = s.try_clone()?;
        let paired = secure::pair(&mut s, &pc_id, &pc_name, move |code, name| {
            let (tx, rx) = channel();
            {
                let mut st = me.st.lock().unwrap();
                st.pair_code = Some((code.to_string(), name.to_string()));
                st.pair_answer = Some(tx);
            }
            let ok = rx.recv_timeout(Duration::from_secs(PAIR_SECONDS)).unwrap_or(false);
            me.st.lock().unwrap().pair_code = None;
            let _ = stream.set_read_timeout(Some(Duration::from_secs(PAIR_SECONDS))); // the phone's user may be slower
            ok
        })?;
        let mut cfg = self.cfg.lock().unwrap();
        cfg["phones"][&paired.phone_id] = json!({"name": paired.name, "key": B64.encode(&paired.key)});
        config::save(&cfg);
        Ok(())
    }

    pub fn answer_pair(&self, ok: bool) {
        if let Some(tx) = self.st.lock().unwrap().pair_answer.take() {
            let _ = tx.send(ok);
        }
    }

    // ---------- network ----------

    /// Audio and replies arrive here; pings and the manual-IP search leave from here.
    fn net_loop(self: &Arc<Self>) {
        let sock = match UdpSocket::bind(("0.0.0.0", 0)) {
            Ok(s) => s,
            Err(e) => return log(&format!("no UDP socket: {e}")),
        };
        let _ = sock.set_read_timeout(Some(Duration::from_millis(100)));
        let mut buf = [0u8; 4096];
        let mut next_tick = Instant::now();
        let mut next_ping = Instant::now();
        let mut next_drift = Instant::now() + Duration::from_secs(5);
        while !self.stop.load(Ordering::Relaxed) {
            let now = Instant::now();
            if now >= next_tick {
                next_tick = now + Duration::from_millis(500);
                let session = self.session.lock().unwrap().clone();
                if let Some(s) = session {
                    let ip = self.st.lock().unwrap().session_ip.clone();
                    let _ = sock.send_to(&s.ping(), (ip.as_str(), PORT));
                    if now >= next_ping {
                        next_ping = now + Duration::from_secs(1);
                        self.send(json!({"t": "ping", "c": micros(self.epoch)}));
                    }
                } else {
                    let manual = self.setting("phone_ip").as_str().unwrap_or("").trim().to_string();
                    if !manual.is_empty() {
                        let _ = sock.send_to(b"NMIC2 FIND", (manual.as_str(), PORT));
                    }
                }
            }
            if now >= next_drift {
                next_drift = now + Duration::from_secs(5);
                self.player.trim_drift();
            }
            match sock.recv_from(&mut buf) {
                Ok((n, addr)) => self.on_packet(&buf[..n], addr),
                Err(_) => continue, // timeout, or Windows reporting "port unreachable"
            }
        }
    }

    /// Broadcasts from every local address: with several adapters (VPN, virtual switches)
    /// Windows would otherwise pick just one of them.
    fn discover_loop(self: &Arc<Self>) {
        let mut socks: HashMap<Ipv4Addr, UdpSocket> = HashMap::new();
        let mut buf = [0u8; 512];
        while !self.stop.load(Ordering::Relaxed) {
            let manual = !self.setting("phone_ip").as_str().unwrap_or("").trim().is_empty();
            if self.connected() || manual {
                std::thread::sleep(Duration::from_millis(500));
                continue;
            }
            let ips: Vec<Ipv4Addr> = if_addrs::get_if_addrs()
                .unwrap_or_default()
                .into_iter()
                .filter_map(|i| match i.ip() {
                    IpAddr::V4(v) if !v.is_loopback() && !v.is_link_local() => Some(v),
                    _ => None,
                })
                .collect();
            socks.retain(|ip, _| ips.contains(ip));
            for ip in &ips {
                if !socks.contains_key(ip) {
                    if let Ok(s) = UdpSocket::bind((*ip, 0)) {
                        let _ = s.set_broadcast(true);
                        let _ = s.set_nonblocking(true);
                        socks.insert(*ip, s);
                    }
                }
            }
            for (ip, s) in &socks {
                let o = ip.octets();
                for dest in [Ipv4Addr::BROADCAST, Ipv4Addr::new(o[0], o[1], o[2], 255)] {
                    let _ = s.send_to(b"NMIC2 FIND", (dest, PORT));
                }
            }
            for _ in 0..10 {
                std::thread::sleep(Duration::from_millis(50));
                for s in socks.values() {
                    while let Ok((n, addr)) = s.recv_from(&mut buf) {
                        self.on_packet(&buf[..n], addr);
                    }
                }
            }
        }
    }

    fn on_packet(&self, data: &[u8], addr: SocketAddr) {
        if data.starts_with(b"NMIC2 HERE ") {
            let text = String::from_utf8_lossy(data);
            let parts: Vec<&str> = text.splitn(4, ' ').collect();
            if parts.len() != 4 {
                return;
            }
            let ip = addr.ip().to_string();
            let wanted = self.setting("phone_ip").as_str().unwrap_or("").trim().to_string();
            let paired = |id: &str| self.cfg.lock().unwrap()["phones"].get(id).is_some();
            let mut st = self.st.lock().unwrap();
            let current = st.found_at.map(|t| t.elapsed() < Duration::from_secs(5)).unwrap_or(false) && st.phone.is_some();
            // Keep to one phone while it answers, preferring one that is paired.
            let keep = match &st.phone {
                Some((pip, pid)) if current => *pip == ip || (paired(parts[2]) && !paired(pid)),
                _ => true,
            };
            if (wanted.is_empty() || wanted == ip) && keep {
                st.phone = Some((ip, parts[2].to_string()));
                st.phone_name = parts[3].to_string();
                st.found_at = Some(Instant::now());
            }
            return;
        }
        let session = self.session.lock().unwrap().clone();
        let Some(session) = session else { return };
        if addr.ip().to_string() != self.st.lock().unwrap().session_ip {
            return;
        }
        let Some((seq, flags, pcm)) = session.open_audio(data) else { return };
        let mut st = self.st.lock().unwrap();
        if let Some(last) = st.last_seq {
            if seq <= last {
                return; // late, duplicate or replayed
            }
        }
        let muted = flags & 1 != 0;
        // The phone skips sequence numbers while muted; those are not losses.
        if let (Some(last), false) = (st.last_seq, muted || st.muted) {
            st.lost += (seq - last - 1) as u64;
        }
        st.last_seq = Some(seq);
        st.last_audio = Some(Instant::now());
        st.muted = muted;
        let samples: Vec<i16> = pcm.chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]])).collect();
        if muted || samples.is_empty() {
            st.level = 0.0;
            return;
        }
        st.level = samples.iter().map(|s| (*s as i32).unsigned_abs()).max().unwrap_or(0) as f32 / 32768.0;
        if let Some((rec, want, mode)) = st.recording.as_mut() {
            rec.extend_from_slice(&samples);
            if rec.len() >= *want {
                let (rec, mode) = (std::mem::take(rec), mode.clone());
                st.recording = None;
                let name = format!("{mode} {}.wav", crate::files::stamp());
                let path = crate::files::samples_folder().join(&name);
                st.sample_saved = Some(match crate::files::write_wav(&path, &rec, crate::audio::RATE as u32) {
                    Ok(()) => name,
                    Err(e) => format!("nothing: could not write the file ({e})"),
                });
            }
        }
        drop(st);
        self.player.push(&samples);
    }

    // ---------- pairing and session ----------

    fn link_loop(self: &Arc<Self>) {
        while !self.stop.load(Ordering::Relaxed) {
            std::thread::sleep(Duration::from_secs(1));
            let (phone, key) = {
                let st = self.st.lock().unwrap();
                let fresh = st.found_at.map(|t| t.elapsed() < Duration::from_secs(5)).unwrap_or(false);
                if st.paused || st.pairing || !fresh {
                    continue;
                }
                let Some(phone) = st.phone.clone() else { continue };
                let key = self.cfg.lock().unwrap()["phones"][&phone.1]["key"].as_str().map(str::to_string);
                match key.and_then(|k| B64.decode(k).ok()) {
                    Some(k) => (phone, k),
                    None => continue,
                }
            };
            let result = self.run_session(&phone.0, &key);
            let mut st = self.st.lock().unwrap();
            st.refused = match result {
                Err(secure::Error::Denied(r)) => r,
                Err(secure::Error::Bad(m)) if m != "connection closed" => m.to_string(),
                _ => String::new(),
            };
        }
    }

    fn run_session(self: &Arc<Self>, ip: &str, key: &[u8]) -> secure::Result<()> {
        let s = dial(ip)?;
        s.set_read_timeout(Some(Duration::from_secs(6)))?;
        let pc_id = self.setting("pc_id").as_str().unwrap_or("").to_string();
        let session = Arc::new(secure::connect(s, &pc_id, key)?);
        session.set_read_timeout(Duration::from_secs(6)); // the phone answers our pings every second
        {
            let mut st = self.st.lock().unwrap();
            st.refused.clear();
            st.last_seq = None;
            st.best_rtt = None;
            st.rtt_ms = None;
            st.info = json!({});
            st.stats = json!({});
            st.settings = json!({});
            st.muted = false;
            st.session_ip = ip.to_string();
        }
        self.player.clear();
        self.video.reset();
        *self.video.message.lock().unwrap() = "off";
        *self.session.lock().unwrap() = Some(session.clone());
        log(&format!("connected to {}", self.st.lock().unwrap().phone_name));
        let result = loop {
            match session.recv() {
                Ok(data) => self.on_record(&data),
                Err(e) => break e,
            }
        };
        log(&format!("disconnected: {result}"));
        *self.session.lock().unwrap() = None;
        session.close();
        *self.video.message.lock().unwrap() = "nophone";
        let mut st = self.st.lock().unwrap();
        st.info = json!({});
        st.stats = json!({});
        st.settings = json!({});
        st.level = 0.0;
        Err(result)
    }

    fn on_record(&self, data: &[u8]) {
        match data.first() {
            Some(2) => self.video.feed(data),
            Some(0) => {
                let Ok(message) = serde_json::from_slice::<Value>(&data[1..]) else { return };
                let mut st = self.st.lock().unwrap();
                match message["t"].as_str() {
                    Some("pong") => {
                        let rtt = micros(self.epoch) - message["c"].as_i64().unwrap_or(0);
                        st.rtt_ms = Some(rtt as f64 / 1000.0);
                        // the quickest round trip gives the best estimate of the phone's clock
                        match st.best_rtt {
                            Some(b) if rtt > b => st.best_rtt = Some(b + 200), // the clocks drift: let old estimates expire
                            _ => {
                                st.best_rtt = Some(rtt);
                                let (c, p) = (message["c"].as_f64().unwrap_or(0.0), message["p"].as_f64().unwrap_or(0.0));
                                *self.video.clock_offset.lock().unwrap() = Some(p - (c + rtt as f64 / 2.0));
                            }
                        }
                    }
                    Some("stats") => st.stats = message,
                    Some("gain") => st.auto_gain = message["db"].as_f64(),
                    Some("settings") => st.settings = message,
                    Some("info") => {
                        let turn = message["rot"].as_u64().filter(|t| [0, 90, 180, 270].contains(t)).unwrap_or(0) as u32;
                        *self.video.turn.lock().unwrap() = turn;
                        self.video.mirror.store(message["mirror"].as_bool().unwrap_or(false), Ordering::Relaxed);
                        *self.video.message.lock().unwrap() =
                            if message["cam"].as_bool().unwrap_or(false) { "starting" } else { "off" };
                        st.info = message;
                    }
                    _ => {}
                }
            }
            _ => {}
        }
    }
}

fn dial(ip: &str) -> std::io::Result<TcpStream> {
    let addr: SocketAddr = format!("{ip}:{PORT}").parse().map_err(|_| std::io::Error::other("bad address"))?;
    let s = TcpStream::connect_timeout(&addr, Duration::from_secs(5))?;
    s.set_nodelay(true)?;
    Ok(s)
}

/// Phone models come as codes; show the S25 by its name.
fn nice(model: &str) -> String {
    match model {
        "SM-S931B" | "SM-S931U" | "SM-S9310" => "Galaxy S25".into(),
        "SM-S936B" | "SM-S936U" => "Galaxy S25+".into(),
        "SM-S938B" | "SM-S938U" => "Galaxy S25 Ultra".into(),
        "" => "phone".into(),
        m => m.into(),
    }
}
