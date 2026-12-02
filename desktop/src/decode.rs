//! H.264 / HEVC decoding with Windows' own Media Foundation decoders (no extra download).
//! Input is Annex B data with parameter sets on key frames; output is NV12.

use windows::core::{Interface, GUID};
use windows::Win32::Media::MediaFoundation::*;
use windows::Win32::System::Com::{CoInitializeEx, COINIT_MULTITHREADED};

/// A decoded picture: in memory (software decoding) or on the GPU (hardware decoding).
pub enum Output {
    Cpu(Frame),
    Gpu { texture: windows::Win32::Graphics::Direct3D11::ID3D11Texture2D, index: u32, width: u32, height: u32 },
}

/// One decoded picture, cropped to the real size.
pub struct Frame {
    pub width: usize,
    pub height: usize,
    pub nv12: Vec<u8>, // Y plane (width x height) then interleaved UV (width x height/2)
}

pub struct Decoder {
    mft: IMFTransform,
    pub hevc: bool,
    pub gpu: bool,
    out_w: usize,
    out_h: usize,  // may be padded, e.g. 1088
    stride: usize,
    show_w: usize, // the real picture
    show_h: usize,
    provides_samples: bool,
    out_size: u32,
}

pub fn init_thread() {
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        let _ = MFStartup(MF_VERSION, MFSTARTUP_FULL);
    }
}

fn find(subtype: GUID) -> windows::core::Result<IMFTransform> {
    unsafe {
        let input = MFT_REGISTER_TYPE_INFO { guidMajorType: MFMediaType_Video, guidSubtype: subtype };
        let mut list: *mut Option<IMFActivate> = std::ptr::null_mut();
        let mut count = 0u32;
        MFTEnumEx(
            MFT_CATEGORY_VIDEO_DECODER,
            MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_LOCALMFT | MFT_ENUM_FLAG_SORTANDFILTER,
            Some(&input),
            None,
            &mut list,
            &mut count,
        )?;
        let items = std::slice::from_raw_parts(list, count as usize);
        let mut result = Err(windows::core::Error::from(MF_E_TOPO_CODEC_NOT_FOUND));
        for a in items.iter().flatten() {
            if let Ok(t) = a.ActivateObject::<IMFTransform>() {
                result = Ok(t);
                break;
            }
        }
        for a in items {
            drop(a.clone());
        }
        windows::Win32::System::Com::CoTaskMemFree(Some(list as *const _));
        result
    }
}

impl Decoder {
    pub fn new(hevc: bool, width: u32, height: u32, gpu: Option<&IMFDXGIDeviceManager>) -> Result<Self, String> {
        let subtype = if hevc { MFVideoFormat_HEVC } else { MFVideoFormat_H264 };
        let mft = find(subtype).map_err(|_| {
            if hevc {
                "This PC cannot decode HEVC. Install Microsoft's HEVC Video Extensions, or choose H.264 on the phone.".to_string()
            } else {
                "Windows has no H.264 decoder".to_string()
            }
        })?;
        let mut on_gpu = false;
        unsafe {
            if let Ok(attrs) = mft.GetAttributes() {
                let _ = attrs.SetUINT32(&MF_LOW_LATENCY, 1);
                // hardware decoding: the decoder writes straight into GPU textures
                if let Some(m) = gpu {
                    if attrs.GetUINT32(&MF_SA_D3D11_AWARE).unwrap_or(0) != 0 {
                        on_gpu = mft.ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, m.as_raw() as usize).is_ok();
                    }
                }
            }
            let input = MFCreateMediaType().map_err(|e| e.to_string())?;
            input.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video).map_err(|e| e.to_string())?;
            input.SetGUID(&MF_MT_SUBTYPE, &subtype).map_err(|e| e.to_string())?;
            input.SetUINT64(&MF_MT_FRAME_SIZE, ((width as u64) << 32) | height as u64).map_err(|e| e.to_string())?;
            input.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32).map_err(|e| e.to_string())?;
            mft.SetInputType(0, &input, 0).map_err(|e| format!("decoder refused the stream: {e}"))?;
        }
        let mut d = Decoder {
            mft,
            hevc,
            gpu: on_gpu,
            out_w: width as usize,
            out_h: height as usize,
            stride: width as usize,
            show_w: width as usize,
            show_h: height as usize,
            provides_samples: false,
            out_size: 0,
        };
        d.pick_output()?;
        unsafe {
            let _ = d.mft.ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
            let _ = d.mft.ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        }
        Ok(d)
    }

    /// Chooses NV12 output and reads the sizes it implies.
    fn pick_output(&mut self) -> Result<(), String> {
        unsafe {
            let mut i = 0;
            loop {
                let t = self.mft.GetOutputAvailableType(0, i).map_err(|_| "decoder offers no NV12 output".to_string())?;
                if t.GetGUID(&MF_MT_SUBTYPE).ok() == Some(MFVideoFormat_NV12) {
                    self.mft.SetOutputType(0, &t, 0).map_err(|e| e.to_string())?;
                    if let Ok(size) = t.GetUINT64(&MF_MT_FRAME_SIZE) {
                        self.out_w = (size >> 32) as usize;
                        self.out_h = (size & 0xffff_ffff) as usize;
                    }
                    self.stride = t.GetUINT32(&MF_MT_DEFAULT_STRIDE).map(|s| s as i32 as isize).unwrap_or(0).unsigned_abs();
                    if self.stride < self.out_w {
                        self.stride = self.out_w;
                    }
                    // The visible part, when the coded size is padded (1080 coded as 1088).
                    let mut blob = MFVideoArea::default();
                    let ok = t.GetBlob(
                        &MF_MT_MINIMUM_DISPLAY_APERTURE,
                        std::slice::from_raw_parts_mut(&mut blob as *mut _ as *mut u8, std::mem::size_of::<MFVideoArea>()),
                        None,
                    );
                    if ok.is_ok() && blob.Area.cx > 0 && blob.Area.cy > 0 {
                        self.show_w = blob.Area.cx as usize;
                        self.show_h = blob.Area.cy as usize;
                    } else {
                        self.show_w = self.out_w;
                        self.show_h = self.out_h;
                    }
                    let info = self.mft.GetOutputStreamInfo(0).map_err(|e| e.to_string())?;
                    self.provides_samples = info.dwFlags
                        & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES.0 as u32 | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES.0 as u32)
                        != 0;
                    self.out_size = info.cbSize.max((self.stride * self.out_h * 3 / 2) as u32);
                    return Ok(());
                }
                i += 1;
            }
        }
    }

    /// Feeds one access unit and returns the pictures that came out.
    pub fn decode(&mut self, data: &[u8], time_us: i64) -> Result<Vec<Output>, String> {
        unsafe {
            let buffer = MFCreateMemoryBuffer(data.len() as u32).map_err(|e| e.to_string())?;
            let mut ptr = std::ptr::null_mut();
            buffer.Lock(&mut ptr, None, None).map_err(|e| e.to_string())?;
            std::ptr::copy_nonoverlapping(data.as_ptr(), ptr, data.len());
            buffer.Unlock().map_err(|e| e.to_string())?;
            buffer.SetCurrentLength(data.len() as u32).map_err(|e| e.to_string())?;
            let sample = MFCreateSample().map_err(|e| e.to_string())?;
            sample.AddBuffer(&buffer).map_err(|e| e.to_string())?;
            let _ = sample.SetSampleTime(time_us * 10);
            if let Err(e) = self.mft.ProcessInput(0, &sample, 0) {
                if e.code() != MF_E_NOTACCEPTING {
                    return Err(format!("decoder input: {e}"));
                }
            }
        }
        let mut frames = Vec::new();
        loop {
            match self.pull()? {
                Some(f) => frames.push(f),
                None => break,
            }
        }
        Ok(frames)
    }

    fn pull(&mut self) -> Result<Option<Output>, String> {
        unsafe {
            let own = if self.provides_samples {
                None
            } else {
                let s = MFCreateSample().map_err(|e| e.to_string())?;
                let b = MFCreateMemoryBuffer(self.out_size).map_err(|e| e.to_string())?;
                s.AddBuffer(&b).map_err(|e| e.to_string())?;
                Some(s)
            };
            let mut out = [MFT_OUTPUT_DATA_BUFFER {
                dwStreamID: 0,
                pSample: std::mem::ManuallyDrop::new(own),
                dwStatus: 0,
                pEvents: std::mem::ManuallyDrop::new(None),
            }];
            let mut status = 0u32;
            let result = self.mft.ProcessOutput(0, &mut out, &mut status);
            let sample = std::mem::ManuallyDrop::take(&mut out[0].pSample);
            drop(std::mem::ManuallyDrop::take(&mut out[0].pEvents));
            match result {
                Ok(()) => {}
                Err(e) if e.code() == MF_E_TRANSFORM_NEED_MORE_INPUT => return Ok(None),
                Err(e) if e.code() == MF_E_TRANSFORM_STREAM_CHANGE => {
                    self.pick_output()?;
                    return self.pull();
                }
                Err(e) => return Err(format!("decoder output: {e}")),
            }
            let Some(sample) = sample else { return Ok(None) };
            if self.gpu {
                let buffer = sample.GetBufferByIndex(0).map_err(|e| e.to_string())?;
                let dxgi: IMFDXGIBuffer = buffer.cast().map_err(|e| e.to_string())?;
                let mut raw = std::ptr::null_mut();
                dxgi.GetResource(&windows::Win32::Graphics::Direct3D11::ID3D11Texture2D::IID, &mut raw).map_err(|e| e.to_string())?;
                let texture = windows::Win32::Graphics::Direct3D11::ID3D11Texture2D::from_raw(raw);
                let index = dxgi.GetSubresourceIndex().map_err(|e| e.to_string())?;
                return Ok(Some(Output::Gpu { texture, index, width: (self.show_w & !1) as u32, height: (self.show_h & !1) as u32 }));
            }
            let buffer = sample.ConvertToContiguousBuffer().map_err(|e| e.to_string())?;
            let mut ptr = std::ptr::null_mut();
            let mut len = 0u32;
            buffer.Lock(&mut ptr, None, Some(&mut len)).map_err(|e| e.to_string())?;
            let src = std::slice::from_raw_parts(ptr, len as usize);
            let frame = self.crop(src);
            let _ = buffer.Unlock();
            Ok(frame.map(Output::Cpu))
        }
    }

    fn crop(&self, src: &[u8]) -> Option<Frame> {
        let (w, h, stride) = (self.show_w & !1, self.show_h & !1, self.stride);
        let uv_start = stride * self.out_h;
        if src.len() < uv_start + stride * (h / 2) {
            return None;
        }
        let mut nv12 = Vec::with_capacity(w * h * 3 / 2);
        for y in 0..h {
            nv12.extend_from_slice(&src[y * stride..y * stride + w]);
        }
        for y in 0..h / 2 {
            let row = uv_start + y * stride;
            nv12.extend_from_slice(&src[row..row + w]);
        }
        Some(Frame { width: w, height: h, nv12 })
    }
}

/// Is this a usable interface? (keeps `Interface` in use for the cast helpers)
#[allow(dead_code)]
fn _assert_interface<T: Interface>() {}
