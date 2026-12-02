//! Takes video packets from the network, decodes them, turns and fits each picture into the
//! 1920x1080 webcam frame, and keeps a small JPEG for the window's preview.
//!
//! Packet (TCP record type 2): type, flags (1 = key frame, 2 = HEVC), u64 capture time (us), data.

use crate::decode::{self, Decoder, Frame, Output};
use crate::gpu::{Gpu, Sideways};
use crate::webcam::Webcam;
use fast_image_resize::images::{Image, ImageRef};
use fast_image_resize::{FilterType, PixelType, ResizeAlg, ResizeOptions, Resizer};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

/// The webcam frame when nothing bigger is coming: placeholders, and phones sending 1080p or less.
pub const W: usize = 1920;
pub const H: usize = 1080;

/// The 16:9 frame for a picture of this size once upright: 4K for 4K, 1440p for 1440p,
/// otherwise 1080p (never smaller: programs expect at least that), and never above `max_h`.
fn frame_size(w: usize, h: usize, turn: u32, max_h: usize) -> (usize, usize) {
    let (uw, uh) = if turn == 90 || turn == 270 { (h, w) } else { (w, h) };
    let big = uw.max(uh * 16 / 9);
    let fh = if big >= 3840 { 2160 } else if big >= 2560 { 1440 } else { 1080 };
    let fh = fh.min(max_h.max(1080));
    (fh * 16 / 9, fh)
}
const PREVIEW_W: usize = 640;
const PREVIEW_H: usize = 360;
const MAX_QUEUE: usize = 12;

/// What the window shows about the video.
#[derive(Default, Clone, serde::Serialize)]
pub struct Stats {
    pub active: bool,
    pub width: usize,
    pub height: usize,
    pub fps: f64,
    pub mbps: f64,
    pub delay_ms: Option<f64>,
    pub error: String,
    pub webcam_in_use: bool,
    pub gpu: bool,      // decoding and scaling on the graphics card
    pub work_ms: f64,   // average time to decode and draw one frame
    pub skipped: u32,   // times it fell behind and started again from a key frame, this second
}

struct Queue {
    items: VecDeque<(u8, i64, Vec<u8>)>,
    waiting_for_key: bool,
    stop: bool,
}

pub struct Video {
    queue: Mutex<Queue>,
    wake: Condvar,
    pub turn: Mutex<u32>,
    pub mirror: AtomicBool,
    pub message: Mutex<&'static str>, // which placeholder the webcam shows without video
    pub clock_offset: Mutex<Option<f64>>, // phone clock minus ours, microseconds
    pub want_preview: AtomicBool,
    preview: Mutex<Option<Vec<u8>>>,
    stats: Mutex<Stats>,
    need_key: Box<dyn Fn() + Send + Sync>,
    skips: Mutex<u32>,
    snap_wanted: AtomicBool,
    snap: Mutex<Option<(Vec<u8>, usize, usize, (usize, usize, usize, usize))>>, // frame, its size, where the picture is
    pub webcam: Arc<Webcam>,
    epoch: Instant,
}

impl Video {
    pub fn start(webcam: Arc<Webcam>, epoch: Instant, need_key: impl Fn() + Send + Sync + 'static) -> Arc<Self> {
        let v = Arc::new(Video {
            queue: Mutex::new(Queue { items: VecDeque::new(), waiting_for_key: true, stop: false }),
            wake: Condvar::new(),
            turn: Mutex::new(0),
            mirror: AtomicBool::new(false),
            message: Mutex::new("nophone"),
            clock_offset: Mutex::new(None),
            want_preview: AtomicBool::new(true),
            preview: Mutex::new(None),
            stats: Mutex::new(Stats::default()),
            need_key: Box::new(need_key),
            skips: Mutex::new(0),
            snap_wanted: AtomicBool::new(false),
            snap: Mutex::new(None),
            webcam,
            epoch,
        });
        let me = v.clone();
        std::thread::Builder::new().name("video".into()).spawn(move || me.run()).expect("video thread");
        v
    }

    pub fn stop(&self) {
        self.queue.lock().unwrap().stop = true;
        self.wake.notify_all();
    }

    /// A new connection: forget the old stream.
    pub fn reset(&self) {
        let mut q = self.queue.lock().unwrap();
        q.items.clear();
        q.waiting_for_key = true;
        *self.clock_offset.lock().unwrap() = None;
    }

    pub fn feed(&self, data: &[u8]) {
        if data.len() < 11 {
            return;
        }
        let flags = data[1];
        let pts = i64::from_be_bytes(data[2..10].try_into().unwrap());
        let key = flags & 1 != 0;
        let mut ask = false;
        {
            let mut q = self.queue.lock().unwrap();
            if q.waiting_for_key && !key {
                return;
            }
            q.waiting_for_key = false;
            if q.items.len() >= MAX_QUEUE {
                // decoding cannot keep up: start again from a key frame
                q.items.clear();
                *self.skips.lock().unwrap() += 1;
                if !key {
                    q.waiting_for_key = true;
                    ask = true;
                }
            }
            if !q.waiting_for_key {
                q.items.push_back((flags, pts, data[10..].to_vec()));
                self.wake.notify_one();
            }
        }
        if ask {
            (self.need_key)();
        }
    }

    /// The next frame, as RGB without the black bars: (pixels, width, height).
    pub fn snapshot(&self) -> Option<(Vec<u8>, usize, usize)> {
        if !self.stats.lock().unwrap().active {
            return None;
        }
        *self.snap.lock().unwrap() = None;
        self.snap_wanted.store(true, Ordering::Relaxed);
        for _ in 0..75 {
            std::thread::sleep(Duration::from_millis(20));
            if let Some((frame, fw, fh, (left, top, w, h))) = self.snap.lock().unwrap().take() {
                return Some((crate::files::nv12_to_rgb(&frame, fw, fh, left, top, w, h), w, h));
            }
        }
        None
    }

    pub fn take_preview(&self) -> Option<Vec<u8>> {
        self.preview.lock().unwrap().take()
    }

    pub fn stats(&self) -> Stats {
        let mut s = self.stats.lock().unwrap().clone();
        s.webcam_in_use = self.webcam.in_use();
        s
    }

    fn run(self: Arc<Self>) {
        decode::init_thread();
        let mut decoder: Option<Decoder> = None;
        let (mut ow, mut oh) = (W, H);
        let mut canvas = blank(ow, oh);
        let placeholders = Placeholders::load();
        let mut shown: Option<&'static str> = None;
        let mut last_frame = Instant::now() - Duration::from_secs(10);
        let mut last_preview = Instant::now();
        let mut last_idle = Instant::now();
        let (mut frames, mut bytes, mut since) = (0u32, 0usize, Instant::now());
        let mut delays: Vec<f64> = Vec::new();
        let mut resizer = Resizer::new();
        let mut gpu = match Gpu::new(W as u32, H as u32) {
            Ok(mut g) => {
                match calibrate(&mut g, &mut resizer) {
                    Ok(s) => {
                        if s != Sideways::default() {
                            crate::config::log(&format!("graphics driver turns pictures differently: {s:?}"));
                        }
                        g.sideways = s;
                        Some(g)
                    }
                    Err(e) => {
                        // drawing sideways pictures right on this card is not possible: use the CPU
                        crate::config::log(&format!("no GPU video: {e}"));
                        None
                    }
                }
            }
            Err(e) => {
                crate::config::log(&format!("no GPU video: {e}"));
                None
            }
        };
        let mut work = 0f64;
        loop {
            let item = {
                let mut q = self.queue.lock().unwrap();
                if q.items.is_empty() && !q.stop {
                    q = self.wake.wait_timeout(q, Duration::from_millis(250)).unwrap().0;
                }
                if q.stop {
                    return;
                }
                q.items.pop_front().map(|i| (i, q.items.len()))
            };

            // once a second: rates and delay
            if since.elapsed() >= Duration::from_secs(1) {
                let secs = since.elapsed().as_secs_f64();
                let mut s = self.stats.lock().unwrap();
                s.fps = frames as f64 / secs;
                s.mbps = bytes as f64 * 8.0 / secs / 1e6;
                delays.sort_by(|a, b| a.total_cmp(b));
                s.delay_ms = delays.get(delays.len() / 2).copied();
                s.active = last_frame.elapsed() < Duration::from_secs(1);
                s.work_ms = if frames > 0 { work / frames as f64 } else { 0.0 };
                s.gpu = decoder.as_ref().map(|d| d.gpu).unwrap_or(false);
                s.skipped = std::mem::take(&mut *self.skips.lock().unwrap());
                (frames, bytes, since) = (0, 0, Instant::now());
                work = 0.0;
                delays.clear();
            }

            let Some(((flags, pts, data), behind)) = item else {
                // no video: show what is going on, a few times a second
                if last_frame.elapsed() > Duration::from_secs(1) && last_idle.elapsed() > Duration::from_millis(200) {
                    last_idle = Instant::now();
                    self.stats.lock().unwrap().active = false;
                    let msg = *self.message.lock().unwrap();
                    if shown != Some(msg) {
                        shown = Some(msg);
                        (ow, oh) = (W, H);
                        canvas = placeholders.get(msg);
                        *self.preview.lock().unwrap() = Some(preview_jpeg(&canvas, ow, oh));
                    }
                    self.webcam.write(&canvas, ow, oh);
                }
                continue;
            };
            bytes += data.len() + 10;
            let hevc = flags & 2 != 0;
            if decoder.as_ref().map(|d| d.hevc) != Some(hevc) {
                let made = Decoder::new(hevc, 1920, 1080, gpu.as_ref().map(|g| &g.manager))
                    .or_else(|_| Decoder::new(hevc, 1920, 1080, None));
                match made {
                    Ok(d) => {
                        decoder = Some(d);
                        self.stats.lock().unwrap().error.clear();
                    }
                    Err(e) => {
                        self.stats.lock().unwrap().error = e;
                        self.reset();
                        continue;
                    }
                }
            }
            let started = Instant::now();
            let out = decoder.as_mut().unwrap().decode(&data, pts);
            let pictures = match out {
                Ok(p) => p,
                Err(e) => {
                    crate::config::log(&format!("video: {e}"));
                    decoder = None;
                    self.reset();
                    (self.need_key)();
                    continue;
                }
            };
            for picture in pictures {
                let (pw, ph) = match &picture {
                    Output::Cpu(f) => (f.width, f.height),
                    Output::Gpu { width, height, .. } => (*width as usize, *height as usize),
                };
                {
                    let mut s = self.stats.lock().unwrap();
                    s.width = pw;
                    s.height = ph;
                }
                if behind <= 4 {
                    // when late, decode but do not draw
                    let turn = *self.turn.lock().unwrap();
                    let mirror = self.mirror.load(Ordering::Relaxed);
                    let size = frame_size(pw, ph, turn, self.webcam.max_height());
                    if size != (ow, oh) {
                        (ow, oh) = size;
                        canvas = blank(ow, oh);
                    }
                    match &picture {
                        Output::Cpu(frame) => compose(frame, turn, mirror, &mut canvas, ow, oh, &mut resizer),
                        Output::Gpu { texture, index, width, height } => {
                            if let (Some(g), true) = (gpu.as_mut(), true) {
                                let drawn = g.resize(ow as u32, oh as u32)
                                    .and_then(|_| g.draw(texture, *index, *width, *height, turn, mirror, &mut canvas));
                                if let Err(e) = drawn {
                                    // the GPU path failed: decode on the CPU from the next key frame
                                    crate::config::log(&format!("GPU drawing failed: {e}"));
                                    gpu = None;
                                    decoder = None;
                                    self.reset();
                                    (self.need_key)();
                                    break;
                                }
                            }
                        }
                    }
                    self.webcam.write(&canvas, ow, oh);
                    shown = None;
                    if self.snap_wanted.swap(false, Ordering::Relaxed) {
                        *self.snap.lock().unwrap() = Some((canvas.clone(), ow, oh, fit(pw, ph, turn, ow, oh)));
                    }
                    if self.want_preview.load(Ordering::Relaxed) && last_preview.elapsed() > Duration::from_millis(66) {
                        last_preview = Instant::now();
                        *self.preview.lock().unwrap() = Some(preview_jpeg(&canvas, ow, oh));
                    }
                }
                last_frame = Instant::now();
                frames += 1;
                work += started.elapsed().as_secs_f64() * 1000.0;
                if let Some(offset) = *self.clock_offset.lock().unwrap() {
                    let now = self.epoch.elapsed().as_micros() as f64;
                    let delay = (now + offset - pts as f64) / 1000.0;
                    if (-50.0..5000.0).contains(&delay) {
                        delays.push(delay);
                    }
                }
            }
        }
    }
}

/// Where an upright picture of this size sits in the frame: (left, top, width, height), a pixel
/// in from each edge so no black bar shows.
fn fit(w: usize, h: usize, turn: u32, fw: usize, fh: usize) -> (usize, usize, usize, usize) {
    let (uw, uh) = if turn == 90 || turn == 270 { (h, w) } else { (w, h) };
    let scale = (fw as f64 / uw as f64).min(fh as f64 / uh as f64);
    let tw = (uw as f64 * scale) as usize / 4 * 4;
    let th = (uh as f64 * scale) as usize / 4 * 4;
    let (left, top) = ((fw - tw) / 4 * 2, (fh - th) / 4 * 2);
    let (cut_x, cut_y) = (if tw < fw { 2 } else { 0 }, if th < fh { 2 } else { 0 });
    (left + cut_x, top + cut_y, tw - 2 * cut_x, th - 2 * cut_y)
}

pub fn blank(w: usize, h: usize) -> Vec<u8> {
    let mut f = vec![128u8; w * h * 3 / 2];
    f[..w * h].fill(16);
    f
}

struct Placeholders(Vec<(&'static str, Vec<u8>)>);

impl Placeholders {
    fn load() -> Self {
        let files: [(&'static str, &[u8]); 3] = [
            ("off", include_bytes!("../assets/off.png")),
            ("nophone", include_bytes!("../assets/nophone.png")),
            ("starting", include_bytes!("../assets/starting.png")),
        ];
        Placeholders(
            files
                .iter()
                .map(|(name, png)| {
                    let mut frame = blank(W, H);
                    if let Ok(mut reader) = png::Decoder::new(*png).read_info() {
                        let mut buf = vec![0; reader.output_buffer_size()];
                        if let Ok(info) = reader.next_frame(&mut buf) {
                            if info.width as usize == W && info.height as usize == H && info.color_type == png::ColorType::Grayscale {
                                frame[..W * H].copy_from_slice(&buf[..W * H]);
                            }
                        }
                    }
                    (*name, frame)
                })
                .collect(),
        )
    }

    fn get(&self, name: &str) -> Vec<u8> {
        self.0.iter().find(|(n, _)| *n == name).map(|(_, f)| f.clone()).unwrap_or_else(|| blank(W, H))
    }
}

/// Draws a decoded frame into the NV12 canvas: upright, fitted, with black bars if needed.
/// Scaling happens before turning, so the turn handles fewer pixels.
fn compose(frame: &Frame, turn: u32, mirror: bool, canvas: &mut [u8], ow: usize, oh: usize, resizer: &mut Resizer) {
    let sideways = turn == 90 || turn == 270;
    let (fw, fh) = (frame.width, frame.height);
    let (uw, uh) = if sideways { (fh, fw) } else { (fw, fh) }; // upright size
    let scale = (ow as f64 / uw as f64).min(oh as f64 / uh as f64);
    let tw = ((uw as f64 * scale) as usize / 4 * 4).max(4);
    let th = ((uh as f64 * scale) as usize / 4 * 4).max(4);
    let (rw, rh) = if sideways { (th, tw) } else { (tw, th) }; // scaled, before turning

    let options = ResizeOptions::new().resize_alg(ResizeAlg::Convolution(FilterType::CatmullRom));
    let (y_src, uv_src) = frame.nv12.split_at(fw * fh);
    let resize = |r: &mut Resizer, src: &[u8], w: usize, h: usize, dw: usize, dh: usize, pt: PixelType| -> Vec<u8> {
        if (w, h) == (dw, dh) {
            return src.to_vec();
        }
        let s = ImageRef::new(w as u32, h as u32, src, pt).expect("plane size");
        let mut d = Image::new(dw as u32, dh as u32, pt);
        r.resize(&s, &mut d, &options).expect("resize");
        d.into_vec()
    };
    let y = resize(resizer, y_src, fw, fh, rw, rh, PixelType::U8);
    let uv = resize(resizer, &uv_src[..fw * fh / 2], fw / 2, fh / 2, rw / 2, rh / 2, PixelType::U8x2);

    if (tw, th) != (ow, oh) {
        canvas[..ow * oh].fill(16);
        canvas[ow * oh..].fill(128);
    }
    let (left, top) = ((ow - tw) / 4 * 2, (oh - th) / 4 * 2);
    // where an upright pixel (i = row, j = column) comes from in the scaled picture
    let source = |i: usize, j: usize, w: usize, h: usize| -> (usize, usize) {
        let j = if mirror { (if sideways { h } else { w }) - 1 - j } else { j };
        match turn {
            90 => (h - 1 - j, i),
            180 => (h - 1 - i, w - 1 - j),
            270 => (j, w - 1 - i),
            _ => (i, j),
        }
    };
    let simple = turn == 0 && !mirror;
    let (y_canvas, uv_canvas) = canvas.split_at_mut(ow * oh);
    for i in 0..th {
        let row = &mut y_canvas[(top + i) * ow + left..(top + i) * ow + left + tw];
        if simple {
            row.copy_from_slice(&y[i * rw..i * rw + tw]);
        } else {
            for (j, px) in row.iter_mut().enumerate() {
                let (si, sj) = source(i, j, rw, rh);
                *px = y[si * rw + sj];
            }
        }
    }
    let (cw, ch, crw, crh) = (tw / 2, th / 2, rw / 2, rh / 2);
    for i in 0..ch {
        let start = (top / 2 + i) * ow + left;
        let row = &mut uv_canvas[start..start + cw * 2];
        if simple {
            row.copy_from_slice(&uv[i * crw * 2..i * crw * 2 + cw * 2]);
        } else {
            for j in 0..cw {
                let (si, sj) = source(i, j, crw, crh);
                row[j * 2] = uv[(si * crw + sj) * 2];
                row[j * 2 + 1] = uv[(si * crw + sj) * 2 + 1];
            }
        }
    }
}

/// A test picture: a bright block in the top-left corner, a grey one in the top-right.
fn test_picture(w: usize, h: usize) -> Frame {
    let mut nv12 = vec![128u8; w * h * 3 / 2];
    nv12[..w * h].fill(20);
    for y in 0..h / 4 {
        for x in 0..w / 4 {
            nv12[y * w + x] = 235;
            nv12[y * w + w - 1 - x] = 120;
        }
    }
    Frame { width: w, height: h, nv12 }
}

/// Brightness (0 dark, 1 grey, 2 bright) near each corner of the picture's place in the frame.
fn corners(canvas: &[u8], fw: usize, fh: usize, w: usize, h: usize, turn: u32) -> [u8; 4] {
    let (left, top, tw, th) = fit(w, h, turn, fw, fh);
    let inset = 8;
    let level = |x: usize, y: usize| match canvas[y * fw + x] {
        v if v > 180 => 2,
        v if v > 70 => 1,
        _ => 0,
    };
    let (r, b) = (left + tw - 1 - inset, top + th - 1 - inset);
    [level(left + inset, top + inset), level(r, top + inset), level(left + inset, b), level(r, b)]
}

/// Graphics drivers disagree about which way a quarter turn goes, and whether a mirror comes
/// before or after it. Finds the settings that make this card draw what the CPU draws.
fn calibrate(gpu: &mut Gpu, resizer: &mut Resizer) -> Result<Sideways, String> {
    let (w, h) = (256usize, 128usize);
    let picture = test_picture(w, h);
    let texture = gpu.upload(&picture.nv12, w as u32, h as u32).map_err(|e| format!("test picture: {e}"))?;
    let (mut want, mut got) = (blank(W, H), blank(W, H));
    let mut matches = |gpu: &mut Gpu, turn: u32, mirror: bool| -> Result<bool, String> {
        compose(&picture, turn, mirror, &mut want, W, H, resizer);
        gpu.draw(&texture, 0, w as u32, h as u32, turn, mirror, &mut got).map_err(|e| e.to_string())?;
        Ok(corners(&want, W, H, w, h, turn) == corners(&got, W, H, w, h, turn))
    };
    // Upright and upside down have only one right answer: if those are wrong, use the CPU.
    for turn in [0, 180] {
        for mirror in [false, true] {
            if !matches(gpu, turn, mirror)? {
                return Err(format!("the graphics card draws turn {turn} mirror {mirror} wrongly"));
            }
        }
    }
    for swap in [false, true] {
        for flip_rows in [true, false] {
            gpu.sideways = Sideways { swap, flip_rows };
            if matches(gpu, 90, false)? && matches(gpu, 270, false)? && matches(gpu, 90, true)? && matches(gpu, 270, true)? {
                return Ok(gpu.sideways);
            }
        }
    }
    gpu.sideways = Sideways::default();
    Err("the graphics card does not turn pictures the expected way".into())
}

/// A small RGB JPEG of the canvas for the window (BT.709, limited range).
fn preview_jpeg(nv12: &[u8], fw: usize, fh: usize) -> Vec<u8> {
    let s = fw / PREVIEW_W; // 3 for 1080p, 6 for 4K
    let mut rgb = Vec::with_capacity(PREVIEW_W * PREVIEW_H * 3);
    for py in 0..PREVIEW_H {
        for px in 0..PREVIEW_W {
            let (x, yy) = (px * s, py * s);
            let luma = (nv12[yy * fw + x] as i32 - 16) * 298;
            let c = fw * fh + (yy / 2) * fw + (x / 2) * 2;
            let (u, v) = (nv12[c] as i32 - 128, nv12[c + 1] as i32 - 128);
            for value in [luma + 459 * v, luma - 55 * u - 136 * v, luma + 541 * u] {
                rgb.push(((value >> 8).clamp(0, 255)) as u8);
            }
        }
    }
    let mut out = Vec::new();
    let encoder = jpeg_encoder::Encoder::new(&mut out, 82);
    let _ = encoder.encode(&rgb, PREVIEW_W as u16, PREVIEW_H as u16, jpeg_encoder::ColorType::Rgb);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(w: usize, h: usize) -> Frame {
        // a bright pixel in the top-left corner of the picture, the rest dark
        let mut nv12 = vec![128u8; w * h * 3 / 2];
        nv12[..w * h].fill(20);
        for y in 0..h / 8 {
            for x in 0..w / 8 {
                nv12[y * w + x] = 235;
            }
        }
        Frame { width: w, height: h, nv12 }
    }

    fn bright_corner(canvas: &[u8], left: usize, top: usize, right: usize, bottom: usize) -> (bool, bool, bool, bool) {
        let at = |x: usize, y: usize| canvas[y * W + x] > 128;
        (at(left + 10, top + 10), at(right - 10, top + 10), at(left + 10, bottom - 10), at(right - 10, bottom - 10))
    }

    #[test]
    fn fits_and_turns() {
        let mut r = Resizer::new();
        let mut c = blank(W, H);
        compose(&frame(1280, 720), 0, false, &mut c, W, H, &mut r);
        assert_eq!(bright_corner(&c, 0, 0, W, H), (true, false, false, false));
        compose(&frame(1280, 720), 180, false, &mut c, W, H, &mut r);
        assert_eq!(bright_corner(&c, 0, 0, W, H), (false, false, false, true));
        compose(&frame(1280, 720), 0, true, &mut c, W, H, &mut r);
        assert_eq!(bright_corner(&c, 0, 0, W, H), (false, true, false, false));
        // sideways: a 1920x1080 sensor picture turned upright is 608x1080 in the middle
        compose(&frame(1920, 1080), 90, false, &mut c, W, H, &mut r);
        let (left, right) = ((W - 608) / 2, (W + 608) / 2);
        assert_eq!(bright_corner(&c, left, 0, right, H), (false, true, false, false));
        assert!(c[540 * W + 100] < 30, "black bars at the sides");
        compose(&frame(1920, 1080), 270, false, &mut c, W, H, &mut r);
        assert_eq!(bright_corner(&c, left, 0, right, H), (false, false, true, false));
    }

    #[test]
    fn four_k_is_scaled_down() {
        let mut r = Resizer::new();
        let mut c = blank(W, H);
        compose(&frame(3840, 2160), 0, false, &mut c, W, H, &mut r);
        assert_eq!(bright_corner(&c, 0, 0, W, H), (true, false, false, false));
    }

    /// The graphics card must draw exactly what the CPU path draws: same turn, same mirror.
    #[test]
    fn gpu_matches_cpu() {
        let Ok(mut gpu) = Gpu::new(W as u32, H as u32) else {
            eprintln!("no GPU here; skipped");
            return;
        };
        let mut r = Resizer::new();
        for (w, h) in [(1280usize, 720usize), (1920, 1080)] {
            let f = frame(w, h);
            let tex = gpu.upload(&f.nv12, w as u32, h as u32).unwrap();
            for turn in [0, 90, 180, 270] {
                for mirror in [false, true] {
                    let (mut a, mut b) = (blank(W, H), blank(W, H));
                    compose(&f, turn, mirror, &mut a, W, H, &mut r);
                    gpu.draw(&tex, 0, w as u32, h as u32, turn, mirror, &mut b).unwrap();
                    let sideways = turn == 90 || turn == 270;
                    let width = if sideways { (H * H / W) / 4 * 4 } else { W };
                    let (left, right) = ((W - width) / 2, (W + width) / 2);
                    assert_eq!(
                        bright_corner(&a, left, 0, right, H),
                        bright_corner(&b, left, 0, right, H),
                        "{w}x{h} turn {turn} mirror {mirror}"
                    );
                    assert!(b[540 * W + 960 + (if sideways { 0 } else { 0 })] < 60, "dark middle");
                }
            }
        }
    }

    /// This card's settings are found, and a wrong setting is told apart from the right one.
    #[test]
    fn calibration_finds_the_turn() {
        let Ok(mut gpu) = Gpu::new(W as u32, H as u32) else {
            eprintln!("no GPU here; skipped");
            return;
        };
        let mut r = Resizer::new();
        let found = calibrate(&mut gpu, &mut r).expect("calibrates");
        eprintln!("this card: {found:?}");
        let (w, h) = (256usize, 128usize);
        let p = test_picture(w, h);
        let tex = gpu.upload(&p.nv12, w as u32, h as u32).unwrap();
        let (mut a, mut b) = (blank(W, H), blank(W, H));
        compose(&p, 90, false, &mut a, W, H, &mut r);
        gpu.sideways = Sideways { swap: !found.swap, ..found };
        gpu.draw(&tex, 0, w as u32, h as u32, 90, false, &mut b).unwrap();
        assert_ne!(corners(&a, W, H, w, h, 90), corners(&b, W, H, w, h, 90), "a wrong turn is noticed");
        gpu.sideways = found;
        gpu.draw(&tex, 0, w as u32, h as u32, 90, false, &mut b).unwrap();
        assert_eq!(corners(&a, W, H, w, h, 90), corners(&b, W, H, w, h, 90));
    }

    #[test]
    fn frame_follows_the_phone() {
        assert_eq!(frame_size(3840, 2160, 0, 2160), (3840, 2160));
        assert_eq!(frame_size(3840, 2160, 90, 2160), (3840, 2160));
        assert_eq!(frame_size(3840, 2160, 0, 1080), (1920, 1080)); // older driver
        assert_eq!(frame_size(2560, 1440, 0, 2160), (2560, 1440));
        assert_eq!(frame_size(1920, 1080, 0, 2160), (1920, 1080));
        assert_eq!(frame_size(1280, 720, 0, 2160), (1920, 1080));
        // and a 4K picture drawn into a 4K frame keeps its corner
        let mut r = Resizer::new();
        let mut c = blank(3840, 2160);
        compose(&frame(3840, 2160), 0, false, &mut c, 3840, 2160, &mut r);
        assert!(c[10 * 3840 + 10] > 128 && c[2150 * 3840 + 3830] < 128);
    }

    #[test]
    fn preview_is_a_jpeg() {
        let j = preview_jpeg(&blank(W, H), W, H);
        assert_eq!(&j[..2], &[0xFF, 0xD8]);
    }
}
