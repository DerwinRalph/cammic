//! Settings and the log, in the same place and format as the Python app, so pairings carry over.

use serde_json::{json, Value};
use std::fs;
use std::io::Write;
use std::path::PathBuf;

pub fn folder() -> PathBuf {
    let base = std::env::var_os("APPDATA").map(PathBuf::from).unwrap_or_else(|| PathBuf::from("."));
    base.join("CamMic")
}

fn path() -> PathBuf {
    folder().join("config.json")
}

fn new_id() -> String {
    let mut b = [0u8; 8];
    rand_core::RngCore::fill_bytes(&mut rand_core::OsRng, &mut b);
    b.iter().map(|x| format!("{x:02x}")).collect()
}

pub fn load() -> Value {
    let mut cfg = json!({
        "pc_id": new_id(), "device": "", "buffer_ms": 40, "phone_ip": "",
        "phones": {}, "sync_ms": 0, "webcam": true
    });
    if let Ok(text) = fs::read_to_string(path()) {
        if let Ok(Value::Object(saved)) = serde_json::from_str::<Value>(&text) {
            for (k, v) in saved {
                cfg[k] = v;
            }
        }
    }
    cfg
}

/// Set by the self-test, which must not touch the user's settings.
pub static DRY_RUN: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// Replaced in one step, so a crash or a second reader never sees half a file.
pub fn save(cfg: &Value) {
    if DRY_RUN.load(std::sync::atomic::Ordering::Relaxed) {
        return;
    }
    let _ = fs::create_dir_all(folder());
    let temp = path().with_extension("json.new");
    if let Ok(text) = serde_json::to_string_pretty(cfg) {
        if fs::write(&temp, text).is_ok() {
            let _ = fs::rename(&temp, path());
        }
    }
}

/// A small log of connections and problems, next to the settings.
pub fn log(text: &str) {
    let p = folder().join("log.txt");
    let _ = fs::create_dir_all(folder());
    if fs::metadata(&p).map(|m| m.len() > 200_000).unwrap_or(false) {
        let _ = fs::rename(&p, folder().join("log.txt.old"));
    }
    if let Ok(mut f) = fs::OpenOptions::new().create(true).append(true).open(&p) {
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
        let _ = writeln!(f, "[{now}] {text}");
    }
}
