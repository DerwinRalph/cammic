//! The "CamMic" Windows webcam: the NetworkCamera.dll media source in vcam/, registered once
//! with administrator rights, then fed one 1920x1080 NV12 frame at a time.

use std::path::PathBuf;
use std::sync::Mutex;

const CLSID: &str = "{5B0B7A35-6C0E-4F0B-9C6A-7E0D7B1F4C21}";
/// The driver this app ships with.
pub const DLL: &[u8] = include_bytes!("../../vcam/build/NetworkCamera.dll");

#[derive(PartialEq, Clone, Copy, serde::Serialize)]
#[serde(rename_all = "lowercase")]
pub enum State {
    Ok,
    Missing,
    Outdated,
}

pub fn install_dir() -> PathBuf {
    let base = std::env::var_os("ProgramW6432").or_else(|| std::env::var_os("ProgramFiles")).unwrap_or_else(|| "C:\\Program Files".into());
    PathBuf::from(base).join("CamMic")
}

/// Where Windows loads the webcam from, if it is installed.
pub fn registered() -> Option<PathBuf> {
    let key = format!("Software\\Classes\\CLSID\\{CLSID}\\InprocServer32");
    let path: String = windows_registry::LOCAL_MACHINE.open(&key).ok()?.get_string("").ok()?;
    let p = PathBuf::from(path);
    p.exists().then_some(p)
}

pub fn state() -> State {
    match registered() {
        None => State::Missing,
        Some(p) if std::fs::read(&p).map(|d| d != DLL).unwrap_or(true) => State::Outdated,
        Some(_) => State::Ok,
    }
}

type StartFn = unsafe extern "C" fn() -> i32;
type StopFn = unsafe extern "C" fn();
type WriteFn = unsafe extern "C" fn(*const u8, u32) -> i32;
type InUseFn = unsafe extern "C" fn() -> i32;
type WriteSizedFn = unsafe extern "C" fn(*const u8, u32, u32) -> i32;

struct Loaded {
    _lib: libloading::Library,
    start: StartFn,
    stop: StopFn,
    write: WriteFn,
    write_sized: Option<WriteSizedFn>, // drivers before 4K output lack it
    in_use: InUseFn,
}

#[derive(Default)]
struct Inner {
    lib: Option<Loaded>,
    started: bool,
    error: String,
}

#[derive(Default)]
pub struct Webcam(Mutex<Inner>);

impl Webcam {
    pub fn start(&self) -> bool {
        let mut w = self.0.lock().unwrap();
        if w.started {
            return true;
        }
        w.error.clear();
        let Some(path) = registered() else {
            w.error = "The webcam driver is not installed yet.".into();
            return false;
        };
        if w.lib.is_none() {
            match unsafe { load(&path) } {
                Ok(l) => w.lib = Some(l),
                Err(e) => {
                    w.error = format!("Could not load the webcam: {e}");
                    return false;
                }
            }
        }
        let hr = unsafe { (w.lib.as_ref().unwrap().start)() };
        if hr != 0 {
            w.error = format!("Windows would not start the webcam (0x{:08X}).", hr as u32);
            return false;
        }
        w.started = true;
        true
    }

    pub fn stop(&self) {
        let mut w = self.0.lock().unwrap();
        if w.started {
            w.started = false;
            unsafe { (w.lib.as_ref().unwrap().stop)() };
        }
    }

    /// Forgets the loaded driver, so an updated one is picked up.
    pub fn unload(&self) {
        self.stop();
        self.0.lock().unwrap().lib = None;
    }

    /// One NV12 frame of `width` x `height`. Older drivers only take 1920x1080.
    pub fn write(&self, nv12: &[u8], width: usize, height: usize) {
        let w = self.0.lock().unwrap();
        if !w.started {
            return;
        }
        let lib = w.lib.as_ref().unwrap();
        unsafe {
            match lib.write_sized {
                Some(f) => {
                    f(nv12.as_ptr(), width as u32, height as u32);
                }
                None if (width, height) == (1920, 1080) => {
                    (lib.write)(nv12.as_ptr(), nv12.len() as u32);
                }
                None => {}
            }
        }
    }

    /// The largest frame the installed driver takes.
    pub fn max_height(&self) -> usize {
        match self.0.lock().unwrap().lib.as_ref() {
            Some(l) if l.write_sized.is_some() => 2160,
            Some(_) => 1080,
            None => 2160, // not loaded yet: decide once it is
        }
    }

    pub fn started(&self) -> bool {
        self.0.lock().unwrap().started
    }

    pub fn error(&self) -> String {
        self.0.lock().unwrap().error.clone()
    }

    pub fn in_use(&self) -> bool {
        let w = self.0.lock().unwrap();
        w.started && unsafe { (w.lib.as_ref().unwrap().in_use)() != 0 }
    }
}

unsafe fn load(path: &std::path::Path) -> Result<Loaded, libloading::Error> {
    let lib = libloading::Library::new(path)?;
    Ok(Loaded {
        start: *lib.get::<StartFn>(b"NMCam_Start\0")?,
        stop: *lib.get::<StopFn>(b"NMCam_Stop\0")?,
        write: *lib.get::<WriteFn>(b"NMCam_Write\0")?,
        in_use: *lib.get::<InUseFn>(b"NMCam_InUse\0")?,
        write_sized: lib.get::<WriteSizedFn>(b"NMCam_WriteSized\0").ok().map(|f| *f),
        _lib: lib,
    })
}

// ---------- installing (runs as administrator, in its own copy of this program) ----------

fn run(program: &str, args: &[&str]) -> i32 {
    use std::os::windows::process::CommandExt;
    std::process::Command::new(program)
        .args(args)
        .creation_flags(0x0800_0000) // no console window
        .status()
        .map(|s| s.code().unwrap_or(1))
        .unwrap_or(1)
}

/// `cammic --install-camera`: copies the driver to Program Files and registers it.
pub fn install(remove: bool) -> i32 {
    let system = std::env::var("SystemRoot").unwrap_or_else(|_| "C:\\Windows".into());
    let regsvr = format!("{system}\\System32\\regsvr32.exe");
    let old = registered();
    if remove {
        let code = old.as_ref().map(|p| run(&regsvr, &["/s", "/u", &p.to_string_lossy()])).unwrap_or(0);
        for s in ["FrameServerMonitor", "FrameServer"] {
            run("net", &["stop", s]);
        }
        if let Some(p) = old {
            let _ = std::fs::remove_file(&p);
            if let Some(dir) = p.parent() {
                let _ = std::fs::remove_dir(dir);
            }
        }
        return code;
    }
    // Windows' camera service keeps the driver it has loaded open, often longer than a stop
    // request takes, so overwriting it can fail. Each version therefore gets its own file name:
    // the new one is written beside the old one, registered, and the old one removed once free.
    let note = install_log();
    for s in ["FrameServerMonitor", "FrameServer"] {
        note(&format!("net stop {s}: exit {}", run("net", &["stop", s])));
    }
    let dir = install_dir();
    let target = dir.join(format!("NetworkCamera-{}.dll", version_tag()));
    if let Err(e) = std::fs::create_dir_all(&dir) {
        note(&format!("cannot make {dir:?}: {e}"));
        return 2;
    }
    if std::fs::read(&target).map(|d| d != DLL).unwrap_or(true) {
        if let Err(e) = std::fs::write(&target, DLL) {
            note(&format!("cannot write {target:?}: {e}"));
            return 2;
        }
    }
    note(&format!("wrote {target:?}"));
    if let Some(p) = old.filter(|p| *p != target) {
        note(&format!("unregister {p:?}: exit {}", run(&regsvr, &["/s", "/u", &p.to_string_lossy()])));
    }
    let code = run(&regsvr, &["/s", &target.to_string_lossy()]);
    note(&format!("register {target:?}: exit {code}"));
    // older copies, when nothing holds them any more
    if let Ok(entries) = std::fs::read_dir(&dir) {
        for e in entries.flatten() {
            let p = e.path();
            let name = p.file_name().map(|n| n.to_string_lossy().to_lowercase()).unwrap_or_default();
            if p != target && name.starts_with("networkcamera") && name.ends_with(".dll") {
                note(&format!("remove old {p:?}: {}", if std::fs::remove_file(&p).is_ok() { "done" } else { "still in use, left for next time" }));
            }
        }
    }
    code
}

/// Eight hex digits from the driver's contents: a new name for each version.
fn version_tag() -> String {
    use sha2::Digest;
    sha2::Sha256::digest(DLL)[..4].iter().map(|b| format!("{b:02x}")).collect()
}

/// The installer runs as administrator (possibly another account), so it logs to ProgramData.
fn install_log() -> impl Fn(&str) {
    let base = std::env::var_os("ProgramData").map(PathBuf::from).unwrap_or_else(|| "C:\\ProgramData".into());
    let path = base.join("CamMic").join("install.log");
    let _ = std::fs::create_dir_all(path.parent().unwrap());
    move |text: &str| {
        use std::io::Write;
        if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(&path) {
            let _ = writeln!(f, "{} {text}", crate::files::stamp());
        }
    }
}

/// Shows the Windows administrator prompt and waits. True if it worked.
pub fn ask_install() -> bool {
    use windows::core::{HSTRING, PCWSTR};
    use windows::Win32::System::Threading::{GetExitCodeProcess, WaitForSingleObject};
    use windows::Win32::UI::Shell::{ShellExecuteExW, SEE_MASK_NOCLOSEPROCESS, SHELLEXECUTEINFOW};
    let Ok(exe) = std::env::current_exe() else { return false };
    let file = HSTRING::from(exe.as_os_str());
    let verb = HSTRING::from("runas");
    let params = HSTRING::from("--install-camera");
    let mut info = SHELLEXECUTEINFOW {
        cbSize: std::mem::size_of::<SHELLEXECUTEINFOW>() as u32,
        fMask: SEE_MASK_NOCLOSEPROCESS,
        lpVerb: PCWSTR(verb.as_ptr()),
        lpFile: PCWSTR(file.as_ptr()),
        lpParameters: PCWSTR(params.as_ptr()),
        nShow: 0,
        ..Default::default()
    };
    unsafe {
        if ShellExecuteExW(&mut info).is_err() || info.hProcess.is_invalid() {
            return false;
        }
        WaitForSingleObject(info.hProcess, 120_000);
        let mut code = 1u32;
        let _ = GetExitCodeProcess(info.hProcess, &mut code);
        let _ = windows::Win32::Foundation::CloseHandle(info.hProcess);
        code == 0
    }
}
