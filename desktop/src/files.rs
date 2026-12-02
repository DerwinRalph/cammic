//! Saving things for the user: sound samples (WAV) and camera snapshots (PNG, or the clipboard).

use std::path::PathBuf;
use windows::Win32::UI::Shell::{SHGetKnownFolderPath, FOLDERID_Documents, FOLDERID_Pictures, KNOWN_FOLDER_FLAG};

fn known(id: &windows::core::GUID, fallback: &str) -> PathBuf {
    unsafe {
        if let Ok(p) = SHGetKnownFolderPath(id, KNOWN_FOLDER_FLAG(0), None) {
            let path = p.to_string().unwrap_or_default();
            windows::Win32::System::Com::CoTaskMemFree(Some(p.0 as *const _));
            if !path.is_empty() {
                return PathBuf::from(path);
            }
        }
    }
    PathBuf::from(std::env::var("USERPROFILE").unwrap_or_else(|_| ".".into())).join(fallback)
}

pub fn samples_folder() -> PathBuf {
    known(&FOLDERID_Documents, "Documents").join("CamMic samples")
}

pub fn snapshots_folder() -> PathBuf {
    known(&FOLDERID_Pictures, "Pictures").join("CamMic")
}

/// "2026-12-02 10-15-03", in local time, for file names.
pub fn stamp() -> String {
    let t = unsafe { windows::Win32::System::SystemInformation::GetLocalTime() };
    format!("{:04}-{:02}-{:02} {:02}-{:02}-{:02}", t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute, t.wSecond)
}

/// 16-bit mono WAV.
pub fn write_wav(path: &std::path::Path, samples: &[i16], rate: u32) -> std::io::Result<()> {
    let data = samples.len() as u32 * 2;
    let mut out = Vec::with_capacity(44 + data as usize);
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(36 + data).to_le_bytes());
    out.extend_from_slice(b"WAVEfmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM
    out.extend_from_slice(&1u16.to_le_bytes()); // mono
    out.extend_from_slice(&rate.to_le_bytes());
    out.extend_from_slice(&(rate * 2).to_le_bytes());
    out.extend_from_slice(&2u16.to_le_bytes());
    out.extend_from_slice(&16u16.to_le_bytes());
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data.to_le_bytes());
    for s in samples {
        out.extend_from_slice(&s.to_le_bytes());
    }
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    std::fs::write(path, out)
}

/// RGB from a part of an NV12 frame (BT.709, studio range).
pub fn nv12_to_rgb(nv12: &[u8], stride_w: usize, stride_h: usize, left: usize, top: usize, w: usize, h: usize) -> Vec<u8> {
    let mut rgb = Vec::with_capacity(w * h * 3);
    for y in top..top + h {
        for x in left..left + w {
            let luma = (nv12[y * stride_w + x] as i32 - 16) * 298;
            let c = stride_w * stride_h + (y / 2) * stride_w + (x / 2) * 2;
            let (u, v) = (nv12[c] as i32 - 128, nv12[c + 1] as i32 - 128);
            for value in [luma + 459 * v, luma - 55 * u - 136 * v, luma + 541 * u] {
                rgb.push((value >> 8).clamp(0, 255) as u8);
            }
        }
    }
    rgb
}

pub fn write_png(path: &std::path::Path, rgb: &[u8], w: usize, h: usize) -> Result<(), String> {
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    let file = std::fs::File::create(path).map_err(|e| e.to_string())?;
    let mut enc = png::Encoder::new(std::io::BufWriter::new(file), w as u32, h as u32);
    enc.set_color(png::ColorType::Rgb);
    enc.set_depth(png::BitDepth::Eight);
    let mut writer = enc.write_header().map_err(|e| e.to_string())?;
    writer.write_image_data(rgb).map_err(|e| e.to_string())
}

/// Puts a picture on the clipboard (as a device-independent bitmap, which every app takes).
pub fn copy_image(rgb: &[u8], w: usize, h: usize) -> Result<(), String> {
    use windows::Win32::Foundation::{HANDLE, HGLOBAL};
    use windows::Win32::System::DataExchange::{CloseClipboard, EmptyClipboard, OpenClipboard, SetClipboardData};
    use windows::Win32::System::Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE};
    const CF_DIB: u32 = 8;
    let row = (w * 3 + 3) & !3;
    let mut dib = Vec::with_capacity(40 + row * h);
    dib.extend_from_slice(&40u32.to_le_bytes());
    dib.extend_from_slice(&(w as i32).to_le_bytes());
    dib.extend_from_slice(&(h as i32).to_le_bytes()); // bottom-up
    dib.extend_from_slice(&1u16.to_le_bytes());
    dib.extend_from_slice(&24u16.to_le_bytes());
    dib.extend_from_slice(&0u32.to_le_bytes()); // BI_RGB
    dib.extend_from_slice(&((row * h) as u32).to_le_bytes());
    dib.extend_from_slice(&[0u8; 16]);
    for y in (0..h).rev() {
        let start = dib.len();
        for x in 0..w {
            let i = (y * w + x) * 3;
            dib.extend_from_slice(&[rgb[i + 2], rgb[i + 1], rgb[i]]);
        }
        dib.resize(start + row, 0);
    }
    unsafe {
        let mem: HGLOBAL = GlobalAlloc(GMEM_MOVEABLE, dib.len()).map_err(|e| e.to_string())?;
        let p = GlobalLock(mem) as *mut u8;
        if p.is_null() {
            return Err("out of memory".into());
        }
        std::ptr::copy_nonoverlapping(dib.as_ptr(), p, dib.len());
        let _ = GlobalUnlock(mem);
        OpenClipboard(None).map_err(|e| e.to_string())?;
        let _ = EmptyClipboard();
        let ok = SetClipboardData(CF_DIB, HANDLE(mem.0)).is_ok();
        let _ = CloseClipboard();
        if ok { Ok(()) } else { Err("the clipboard is busy".into()) }
    }
}
