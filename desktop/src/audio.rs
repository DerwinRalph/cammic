//! Plays the phone's microphone (48 kHz mono) into a Windows output device, usually VB-CABLE.
//!
//! A small jitter buffer holds back `target` of sound so Wi-Fi hiccups do not crackle; the
//! device runs at its own rate, so the sound is resampled when that is not 48 kHz.

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{FromSample, SizedSample};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex};

pub const RATE: usize = 48_000;
const PER_MS: usize = RATE / 1000;

#[derive(Default)]
struct Buf {
    q: VecDeque<i16>,
    playing: bool,
    min_fill: Option<usize>,
}

pub struct Player {
    buf: Arc<Mutex<Buf>>,
    target: Arc<AtomicUsize>, // samples
    cmd: Sender<Option<String>>,
    pub error: Arc<Mutex<String>>,
}

pub fn list_outputs() -> Vec<String> {
    let host = cpal::default_host();
    host.output_devices()
        .map(|ds| ds.filter_map(|d| d.name().ok()).collect())
        .unwrap_or_default()
}

impl Player {
    pub fn new() -> Self {
        let buf = Arc::new(Mutex::new(Buf::default()));
        let target = Arc::new(AtomicUsize::new(40 * PER_MS));
        let error = Arc::new(Mutex::new(String::new()));
        let (cmd, rx) = channel::<Option<String>>();
        let (b, t, e) = (buf.clone(), target.clone(), error.clone());
        // cpal streams must stay on the thread that made them.
        std::thread::Builder::new()
            .name("audio-out".into())
            .spawn(move || {
                let mut stream: Option<cpal::Stream> = None;
                while let Ok(name) = rx.recv() {
                    stream = None;
                    *e.lock().unwrap() = String::new();
                    let Some(name) = name else { continue };
                    match open(&name, b.clone(), t.clone()) {
                        Ok(s) => stream = Some(s),
                        Err(msg) => *e.lock().unwrap() = msg,
                    }
                }
                drop(stream);
            })
            .expect("audio thread");
        Player { buf, target, cmd, error }
    }

    /// Plays into the named device, or nothing.
    pub fn open(&self, name: Option<String>) {
        let _ = self.cmd.send(name);
    }

    pub fn set_target_ms(&self, ms: usize) {
        self.target.store(ms * PER_MS, Ordering::Relaxed);
    }

    pub fn push(&self, pcm: &[i16]) {
        let target = self.target.load(Ordering::Relaxed);
        let limit = target + 150 * PER_MS;
        let mut b = self.buf.lock().unwrap();
        b.q.extend(pcm);
        if b.q.len() > limit {
            // the output stalled or is not open: keep the delay bounded
            let extra = b.q.len() - target;
            b.q.drain(..extra);
        }
    }

    pub fn buffered_ms(&self) -> usize {
        self.buf.lock().unwrap().q.len() / PER_MS
    }

    pub fn clear(&self) {
        let mut b = self.buf.lock().unwrap();
        b.q.clear();
        b.playing = false;
    }

    /// The phone's clock runs slightly faster or slower than the sound card's. If the buffer
    /// never came near empty in the last few seconds, the delay has crept up: drop the surplus.
    pub fn trim_drift(&self) {
        let target = self.target.load(Ordering::Relaxed);
        let mut b = self.buf.lock().unwrap();
        let low = b.min_fill.take();
        if let Some(low) = low {
            if b.playing && low > target + 10 * PER_MS {
                let drop = (low - target / 2).min(b.q.len());
                b.q.drain(..drop);
            }
        }
    }
}

fn open(name: &str, buf: Arc<Mutex<Buf>>, target: Arc<AtomicUsize>) -> Result<cpal::Stream, String> {
    let host = cpal::default_host();
    let device = host
        .output_devices()
        .map_err(|e| e.to_string())?
        .find(|d| d.name().map(|n| n == name).unwrap_or(false))
        .ok_or_else(|| "the device is gone".to_string())?;
    let config = device.default_output_config().map_err(|e| e.to_string())?;
    let format = config.sample_format();
    let config: cpal::StreamConfig = config.into();
    let stream = match format {
        cpal::SampleFormat::F32 => build::<f32>(&device, &config, buf, target),
        cpal::SampleFormat::I16 => build::<i16>(&device, &config, buf, target),
        cpal::SampleFormat::I32 => build::<i32>(&device, &config, buf, target),
        cpal::SampleFormat::U16 => build::<u16>(&device, &config, buf, target),
        other => return Err(format!("unsupported sample format {other:?}")),
    }
    .map_err(|e| e.to_string())?;
    stream.play().map_err(|e| e.to_string())?;
    Ok(stream)
}

fn build<T: SizedSample + FromSample<f32>>(
    device: &cpal::Device,
    config: &cpal::StreamConfig,
    buf: Arc<Mutex<Buf>>,
    target: Arc<AtomicUsize>,
) -> Result<cpal::Stream, cpal::BuildStreamError> {
    let channels = config.channels as usize;
    let step = RATE as f64 / config.sample_rate.0 as f64;
    // linear interpolation between the two newest input samples
    let (mut prev, mut next, mut t) = (0f32, 0f32, 1f64);
    device.build_output_stream(
        config,
        move |data: &mut [T], _| {
            let mut b = buf.lock().unwrap();
            if !b.playing && b.q.len() >= target.load(Ordering::Relaxed) {
                b.playing = true;
                b.min_fill = None;
            }
            for frame in data.chunks_mut(channels) {
                let mut value = 0f32;
                if b.playing {
                    while t >= 1.0 {
                        prev = next;
                        match b.q.pop_front() {
                            Some(s) => next = s as f32 / 32768.0,
                            None => {
                                b.playing = false; // ran dry: silence until refilled
                                next = 0.0;
                            }
                        }
                        t -= 1.0;
                    }
                    value = prev + (next - prev) * t as f32;
                    t += step;
                }
                let v = T::from_sample(value);
                for s in frame.iter_mut() {
                    *s = v;
                }
            }
            let fill = b.q.len();
            if b.min_fill.map(|m| fill < m).unwrap_or(true) {
                b.min_fill = Some(fill);
            }
        },
        |e| crate::config::log(&format!("audio output error: {e}")),
        None,
    )
}
