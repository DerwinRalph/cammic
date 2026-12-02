// No console window in release builds.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod audio;
mod config;
mod decode;
mod files;
mod gpu;
mod receiver;
mod secure;
mod video;
mod webcam;

use receiver::Receiver;
use serde_json::{json, Value};
use std::sync::Arc;
use tauri::{Manager, State};

type Rx<'a> = State<'a, Arc<Receiver>>;

#[tauri::command]
fn status(rx: Rx) -> Value {
    rx.status()
}

// off the main thread, which owns the window's COM setup
#[tauri::command(async)]
fn devices(rx: Rx) -> Value {
    json!({ "devices": audio::list_outputs(), "selected": rx.setting("device") })
}

// off the main thread, which owns the window's COM setup
#[tauri::command(async)]
fn set_device(rx: Rx, name: String) {
    rx.set_setting("device", json!(name));
    rx.open_device(&name);
}

// off the main thread, which owns the window's COM setup
#[tauri::command(async)]
fn set_setting(rx: Rx, key: String, value: Value) -> Result<(), String> {
    match key.as_str() {
        "buffer_ms" | "sync_ms" | "phone_ip" | "webcam" => {
            rx.set_setting(&key, value);
            Ok(())
        }
        _ => Err(format!("unknown setting {key}")),
    }
}

/// The newest camera picture as a JPEG data URL, or null if there is none since last time.
#[tauri::command]
fn preview(rx: Rx, visible: bool) -> Option<String> {
    use base64::Engine;
    rx.video.want_preview.store(visible, std::sync::atomic::Ordering::Relaxed);
    rx.video.take_preview().map(|j| format!("data:image/jpeg;base64,{}", base64::engine::general_purpose::STANDARD.encode(j)))
}

// off the main thread, which owns the window's COM setup
#[tauri::command(async)]
fn install_webcam(rx: Rx) {
    rx.inner().install_webcam();
}

// off the main thread, which owns the window's COM setup
#[tauri::command(async)]
fn retry_webcam(rx: Rx) {
    rx.apply_webcam();
}

#[tauri::command]
fn record_sample(rx: Rx, seconds: usize) {
    rx.record_sample(seconds.clamp(1, 60));
}

#[tauri::command(async)]
fn open_samples() {
    let dir = files::samples_folder();
    let _ = std::fs::create_dir_all(&dir);
    let _ = std::process::Command::new("explorer").arg(&dir).spawn();
}

/// Saves the next camera picture to Pictures\CamMic, or puts it on the clipboard.
#[tauri::command(async)]
fn snapshot(rx: Rx, copy: bool) -> Result<String, String> {
    let (rgb, w, h) = rx.video.snapshot().ok_or("There is no camera picture right now")?;
    if copy {
        files::copy_image(&rgb, w, h)?;
        return Ok(format!("Snapshot copied ({w}×{h})"));
    }
    let name = format!("Snapshot {}.png", files::stamp());
    files::write_png(&files::snapshots_folder().join(&name), &rgb, w, h)?;
    Ok(format!("Saved {name} in Pictures\\CamMic"))
}

/// Changes one of the phone's settings, e.g. "cam.zoom" to 2.0.
#[tauri::command]
fn phone_set(rx: Rx, key: String, value: Value) {
    rx.send(json!({"t": "set", "k": key, "v": value}));
}

#[tauri::command]
fn pair(rx: Rx) {
    rx.inner().pair();
}

#[tauri::command]
fn answer_pair(rx: Rx, ok: bool) {
    rx.answer_pair(ok);
}

#[tauri::command]
fn disconnect(rx: Rx) {
    rx.disconnect();
}

#[tauri::command]
fn reconnect(rx: Rx) {
    rx.reconnect();
}

#[tauri::command]
fn forget_phones(rx: Rx) {
    rx.forget_phones();
}

/// One copy at a time (the Python CamMic uses the same event, so the two exclude each other).
/// A second copy signals the first to show its window, then quits.
mod single {
    use windows_sys::Win32::Foundation::{GetLastError, ERROR_ALREADY_EXISTS, HANDLE, WAIT_OBJECT_0};
    use windows_sys::Win32::System::Threading::{CreateEventW, SetEvent, WaitForSingleObject};

    pub struct Event(HANDLE);
    unsafe impl Send for Event {}

    pub fn claim() -> Option<Event> {
        let name: Vec<u16> = "Local\\CamMic.Show\0".encode_utf16().collect();
        unsafe {
            let h = CreateEventW(std::ptr::null(), 0, 0, name.as_ptr());
            if GetLastError() == ERROR_ALREADY_EXISTS {
                SetEvent(h);
                return None;
            }
            Some(Event(h))
        }
    }

    impl Event {
        /// Blocks until another copy asks for the window.
        pub fn wait(&self) -> bool {
            unsafe { WaitForSingleObject(self.0, u32::MAX) == WAIT_OBJECT_0 }
        }
    }
}

/// `cammic --selftest <phone ip>`: pairs and connects with no window, for automated tests.
/// Prints the pairing code (a test taps "Codes match" on the phone) and then what arrives.
fn selftest(ip: &str) {
    use std::time::{Duration, Instant};
    config::DRY_RUN.store(true, std::sync::atomic::Ordering::Relaxed);
    let mut cfg = config::load();
    cfg["pc_id"] = json!("rusttest1");
    cfg["phones"] = json!({});
    cfg["phone_ip"] = json!(ip);
    cfg["device"] = json!("");
    cfg["webcam"] = json!(false);
    println!("START selftest");
    let rx = Receiver::start(cfg);
    let wait = |what: &str, secs: u64, f: &dyn Fn(&Value) -> bool| {
        let end = Instant::now() + Duration::from_secs(secs);
        loop {
            let s = rx.status();
            if f(&s) {
                println!("PASS {what}");
                return s;
            }
            if Instant::now() > end {
                println!("FAIL {what}: {}", s["text"]);
                return s;
            }
            std::thread::sleep(Duration::from_millis(100));
        }
    };
    wait("phone found", 15, &|s| s["state"] == "pair");
    rx.pair();
    let s = wait("pairing code shown", 15, &|s| !s["pair_code"].is_null());
    println!("CODE {}", s["pair_code"]["code"].as_str().unwrap_or(""));
    rx.answer_pair(true);
    wait("connected", 40, &|s| s["connected"] == true);
    wait("phone info arrives", 10, &|s| s["info"]["mic"].is_boolean());
    wait("phone stats arrive", 10, &|s| s["stats"]["battery"].is_number());
    wait("ping measured", 10, &|s| s["rtt_ms"].is_number());
    let s = wait("audio arrives", 10, &|s| s["buffered_ms"].as_u64().unwrap_or(0) > 0 || s["level"].as_f64().unwrap_or(0.0) > 0.0 || s["muted"] == true);
    println!("INFO lost={} rtt={} buffered={}", s["lost"], s["rtt_ms"], s["buffered_ms"]);
    // the test switches the camera on in the phone app now
    println!("CAMERA_ON");
    let s = wait("video arrives and decodes", 25, &|s| s["video"]["active"] == true);
    std::thread::sleep(Duration::from_secs(4));
    let s2 = rx.status();
    println!("VIDEO {}", s2["video"]);
    let v = &s2["video"];
    let fps = v["fps"].as_f64().unwrap_or(0.0);
    println!("{} decoding keeps up ({fps:.1} fps)", if fps > 20.0 { "PASS" } else { "FAIL" });
    println!("{} delay measured", if v["delay_ms"].is_number() { "PASS" } else { "FAIL" });
    let _ = s;
    rx.video.want_preview.store(true, std::sync::atomic::Ordering::Relaxed);
    std::thread::sleep(Duration::from_millis(300));
    match (rx.video.take_preview(), std::env::args().nth(3)) {
        (Some(j), Some(path)) => {
            let _ = std::fs::write(&path, j);
            println!("PASS preview saved");
        }
        (None, _) => println!("FAIL no preview"),
        _ => {}
    }
    // settings from the phone, and changing them from here
    wait("phone settings arrive", 10, &|s| s["remote"]["cam"]["heights"].is_array());
    let was = rx.status()["remote"]["cam"]["mirror"].as_bool().unwrap_or(false);
    rx.send(json!({"t": "set", "k": "cam.mirror", "v": !was}));
    rx.send(json!({"t": "set", "k": "mic.noise_removal", "v": false}));
    wait("PC changes a camera setting", 10, &|s| s["remote"]["cam"]["mirror"].as_bool() == Some(!was));
    wait("PC changes a mic setting", 10, &|s| s["remote"]["mic"]["noise_removal"] == false);
    rx.send(json!({"t": "set", "k": "cam.mirror", "v": was}));
    rx.send(json!({"t": "set", "k": "mic.noise_removal", "v": true}));
    // Auto level on: its gain must reach the PC
    rx.send(json!({"t": "set", "k": "mic.auto_level", "v": true}));
    wait("Auto level's gain arrives live", 10, &|s| s["auto_gain"].is_number());
    // manual camera settings from the PC
    let cam = rx.status()["remote"]["cam"].clone();
    if cam["manual_supported"] == true {
        let iso = cam["iso_min"].as_i64().unwrap_or(100) * 2;
        rx.send(json!({"t": "set", "k": "cam.manual", "v": true}));
        rx.send(json!({"t": "set", "k": "cam.iso", "v": iso}));
        wait("PC sets manual ISO", 10, &|s| s["remote"]["cam"]["manual"] == true && s["remote"]["cam"]["iso"].as_i64() == Some(iso));
        wait("the camera uses that ISO", 10, &|s| s["stats"]["iso"].as_i64() == Some(iso));
        rx.send(json!({"t": "set", "k": "cam.manual", "v": false}));
    } else {
        println!("SKIP manual ISO: this camera has no manual sensor controls");
    }
    if cam["wbs"].as_array().map(|a| a.len() > 1).unwrap_or(false) {
        rx.send(json!({"t": "set", "k": "cam.wb", "v": 5}));
        wait("PC sets white balance", 10, &|s| s["remote"]["cam"]["wb"] == 5);
        rx.send(json!({"t": "set", "k": "cam.wb", "v": 1}));
    }
    println!("REMOTE {}", rx.status()["remote"]["cam"]);
    // snapshot and a short sound sample
    match rx.video.snapshot() {
        Some((rgb, w, h)) if rgb.len() == w * h * 3 && w > 100 && h > 100 => println!("PASS snapshot {w}x{h}"),
        _ => println!("FAIL snapshot"),
    }
    rx.record_sample(2);
    let s = wait("sample recorded", 8, &|s| s["sample"]["recording"] == false && rx.status()["sample"]["saved"].is_null());
    let _ = s;
    let dir = files::samples_folder();
    let newest = std::fs::read_dir(&dir).ok().and_then(|d| d.flatten().max_by_key(|e| e.metadata().and_then(|m| m.modified()).ok()));
    match newest {
        Some(e) if e.metadata().map(|m| m.len() > 48000 * 2 * 2 - 9600).unwrap_or(false) => println!("PASS sample saved {:?}", e.file_name()),
        _ => println!("FAIL no sample file in {dir:?}"),
    }
    rx.disconnect();
    std::thread::sleep(Duration::from_secs(3));
    wait("Disconnect stays disconnected", 1, &|s| s["connected"] == false && s["paused"] == true);
    rx.reconnect();
    wait("Connect comes back", 15, &|s| s["connected"] == true);
    println!("STATS {}", rx.status()["stats"]);
    rx.shutdown();
}

fn show_window(app: &tauri::AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--install-camera") {
        std::process::exit(webcam::install(false));
    }
    if args.iter().any(|a| a == "--uninstall-camera") {
        std::process::exit(webcam::install(true));
    }
    if let Some(i) = args.iter().position(|a| a == "--selftest") {
        return selftest(args.get(i + 1).map(String::as_str).unwrap_or("127.0.0.1"));
    }
    let Some(event) = single::claim() else { return };
    let rx = Receiver::start(config::load());
    let app = tauri::Builder::default()
        .manage(rx.clone())
        .setup(move |app| {
            let handle = app.handle().clone();
            std::thread::spawn(move || {
                while event.wait() {
                    show_window(&handle);
                }
            });
            // Minimizing hides the window to the notification area and keeps streaming;
            // the X button quits.
            use tauri::menu::{Menu, MenuItem};
            use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
            use tauri::menu::PredefinedMenuItem;
            let show = MenuItem::with_id(app, "show", "Show", true, None::<&str>)?;
            let link = MenuItem::with_id(app, "link", "Disconnect", true, None::<&str>)?;
            let mute = MenuItem::with_id(app, "mute", "Mute microphone", false, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "Quit", true, None::<&str>)?;
            let line = PredefinedMenuItem::separator(app)?;
            let menu = Menu::with_items(app, &[&show, &line, &link, &mute, &line, &quit])?;
            let tray = TrayIconBuilder::with_id("main")
                .icon(app.default_window_icon().cloned().expect("icon"))
                .tooltip("CamMic")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, e| {
                    let rx = app.state::<Arc<Receiver>>();
                    match e.id.as_ref() {
                        "show" => show_window(app),
                        "link" if rx.paused() => rx.reconnect(),
                        "link" => rx.disconnect(),
                        "mute" => {
                            if let Some(m) = rx.phone_muted() {
                                rx.send(json!({"t": "set", "k": "mic.muted", "v": !m}));
                            }
                        }
                        "quit" => app.exit(0),
                        _ => {}
                    }
                })
                .on_tray_icon_event(|tray, e| {
                    if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = e {
                        show_window(tray.app_handle());
                    }
                })
                .build(app)?;
            // keep the tooltip on the connection state
            let rx2 = app.state::<Arc<Receiver>>().inner().clone();
            // keep the tooltip and the menu's words on the current state
            std::thread::spawn(move || loop {
                std::thread::sleep(std::time::Duration::from_millis(500));
                let text = rx2.status()["text"].as_str().unwrap_or("").to_string();
                let _ = tray.set_tooltip(Some(format!("CamMic — {text}").chars().take(120).collect::<String>()));
                let _ = link.set_text(if rx2.paused() { "Connect" } else { "Disconnect" });
                match rx2.phone_muted() {
                    Some(m) => {
                        let _ = mute.set_enabled(true);
                        let _ = mute.set_text(if m { "Unmute microphone" } else { "Mute microphone" });
                    }
                    None => {
                        let _ = mute.set_enabled(false);
                    }
                }
            });
            if let Some(w) = app.get_webview_window("main") {
                let w2 = w.clone();
                w.on_window_event(move |e| {
                    if let tauri::WindowEvent::Resized(size) = e {
                        // Windows reports minimizing as a resize to nothing
                        if size.width == 0 || size.height == 0 || w2.is_minimized().unwrap_or(false) {
                            let _ = w2.hide();
                        }
                    }
                });
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            status, devices, set_device, set_setting, pair, answer_pair, disconnect, reconnect, forget_phones,
            preview, install_webcam, retry_webcam, phone_set, record_sample, open_samples, snapshot
        ])
        .build(tauri::generate_context!())
        .expect("CamMic window");
    app.run(move |_, e| {
        if let tauri::RunEvent::Exit = e {
            rx.shutdown();
        }
    });
}
