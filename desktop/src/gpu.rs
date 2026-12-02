//! The GPU half of the video path: the decoder writes into D3D11 textures (hardware decoding),
//! and the GPU's video processor turns, mirrors, scales and letterboxes each picture into the
//! 1920x1080 NV12 webcam frame. Only that finished frame is copied back to the CPU.

use windows::core::Interface;

fn at(step: &'static str) -> impl Fn(windows::core::Error) -> windows::core::Error {
    move |e| windows::core::Error::new(e.code(), format!("{step}: {}", e.message()))
}
use windows::Win32::Foundation::{BOOL, HMODULE, RECT};
use windows::Win32::Graphics::Direct3D::*;
use windows::Win32::Graphics::Direct3D11::*;
use windows::Win32::Graphics::Dxgi::Common::*;
use windows::Win32::Media::MediaFoundation::*;

#[allow(dead_code)] // the device is kept alive here; tests also upload through it
/// How this graphics driver turns a picture a quarter turn. Drivers disagree about the
/// direction, and about whether a mirror comes before or after the turn, so the video thread
/// checks once against the CPU drawing (`video::calibrate`).
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Sideways {
    pub swap: bool,      // the driver's "90" turns the other way
    pub flip_rows: bool, // a mirror is done by flipping rows (it comes before the turn)
}

impl Default for Sideways {
    fn default() -> Self {
        Sideways { swap: false, flip_rows: true }
    }
}

pub struct Gpu {
    pub sideways: Sideways,
    device: ID3D11Device,
    context: ID3D11DeviceContext,
    video: ID3D11VideoDevice,
    vcontext: ID3D11VideoContext,
    vcontext2: Option<ID3D11VideoContext2>,
    pub manager: IMFDXGIDeviceManager,
    out_w: u32,
    out_h: u32,
    output: ID3D11Texture2D,
    staging: ID3D11Texture2D,
    // made for one input size; remade when it changes
    proc: Option<(u32, u32, ID3D11VideoProcessorEnumerator, ID3D11VideoProcessor, ID3D11VideoProcessorOutputView)>,
}

// The device is multithread-protected and used from the video thread only.
unsafe impl Send for Gpu {}

fn texture(device: &ID3D11Device, w: u32, h: u32, staging: bool) -> windows::core::Result<ID3D11Texture2D> {
    let desc = D3D11_TEXTURE2D_DESC {
        Width: w,
        Height: h,
        MipLevels: 1,
        ArraySize: 1,
        Format: DXGI_FORMAT_NV12,
        SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
        Usage: if staging { D3D11_USAGE_STAGING } else { D3D11_USAGE_DEFAULT },
        BindFlags: if staging { 0 } else { D3D11_BIND_RENDER_TARGET.0 as u32 },
        CPUAccessFlags: if staging { D3D11_CPU_ACCESS_READ.0 as u32 } else { 0 },
        MiscFlags: 0,
    };
    let mut t = None;
    unsafe { device.CreateTexture2D(&desc, None, Some(&mut t))? };
    Ok(t.unwrap())
}

/// BT.709, studio range: what the phone sends and what webcams use.
fn bt709() -> D3D11_VIDEO_PROCESSOR_COLOR_SPACE {
    D3D11_VIDEO_PROCESSOR_COLOR_SPACE { _bitfield: (1 << 2) | (1 << 4) }
}

impl Gpu {
    pub fn new(out_w: u32, out_h: u32) -> windows::core::Result<Self> {
        unsafe {
            let mut device = None;
            let mut context = None;
            D3D11CreateDevice(
                None,
                D3D_DRIVER_TYPE_HARDWARE,
                HMODULE::default(),
                D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                Some(&[D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0]),
                D3D11_SDK_VERSION,
                Some(&mut device),
                None,
                Some(&mut context),
            )?;
            let device: ID3D11Device = device.unwrap();
            let context: ID3D11DeviceContext = context.unwrap();
            // The decoder uses the device from its own threads too.
            let _ = device.cast::<ID3D11Multithread>()?.SetMultithreadProtected(true);
            let mut token = 0u32;
            let mut manager = None;
            MFCreateDXGIDeviceManager(&mut token, &mut manager)?;
            let manager: IMFDXGIDeviceManager = manager.unwrap();
            manager.ResetDevice(&device, token)?;
            let video: ID3D11VideoDevice = device.cast()?;
            let vcontext: ID3D11VideoContext = context.cast()?;
            let vcontext2 = context.cast::<ID3D11VideoContext2>().ok();
            let output = texture(&device, out_w, out_h, false)?;
            let staging = texture(&device, out_w, out_h, true)?;
            Ok(Gpu { sideways: Sideways::default(), device, context, video, vcontext, vcontext2, manager, out_w, out_h, output, staging, proc: None })
        }
    }

    /// Makes the output `w` x `h` (it follows the phone's resolution).
    pub fn resize(&mut self, w: u32, h: u32) -> windows::core::Result<()> {
        if (w, h) == (self.out_w, self.out_h) {
            return Ok(());
        }
        self.output = texture(&self.device, w, h, false)?;
        self.staging = texture(&self.device, w, h, true)?;
        self.out_w = w;
        self.out_h = h;
        self.proc = None;
        Ok(())
    }

    fn processor(
        &mut self,
        in_w: u32,
        in_h: u32,
    ) -> windows::core::Result<(ID3D11VideoProcessorEnumerator, ID3D11VideoProcessor, ID3D11VideoProcessorOutputView)> {
        if let Some((w, h, e, p, v)) = &self.proc {
            if (*w, *h) == (in_w, in_h) {
                return Ok((e.clone(), p.clone(), v.clone()));
            }
        }
        unsafe {
            let desc = D3D11_VIDEO_PROCESSOR_CONTENT_DESC {
                InputFrameFormat: D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE,
                InputFrameRate: DXGI_RATIONAL { Numerator: 30, Denominator: 1 },
                InputWidth: in_w,
                InputHeight: in_h,
                OutputFrameRate: DXGI_RATIONAL { Numerator: 30, Denominator: 1 },
                OutputWidth: self.out_w,
                OutputHeight: self.out_h,
                Usage: D3D11_VIDEO_USAGE_PLAYBACK_NORMAL,
            };
            let e = self.video.CreateVideoProcessorEnumerator(&desc).map_err(at("enumerator"))?;
            let p = self.video.CreateVideoProcessor(&e, 0).map_err(at("processor"))?;
            let vdesc = D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC {
                ViewDimension: D3D11_VPOV_DIMENSION_TEXTURE2D,
                Anonymous: D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC_0 { Texture2D: D3D11_TEX2D_VPOV { MipSlice: 0 } },
            };
            let mut view = None;
            self.video.CreateVideoProcessorOutputView(&self.output, &e, &vdesc, Some(&mut view)).map_err(at("output view"))?;
            let view = view.unwrap();
            self.proc = Some((in_w, in_h, e.clone(), p.clone(), view.clone()));
            Ok((e, p, view))
        }
    }

    /// Draws `texture` (slice `index`, visible area `w`x`h`) into `canvas`, upright and fitted.
    pub fn draw(
        &mut self,
        texture: &ID3D11Texture2D,
        index: u32,
        w: u32,
        h: u32,
        turn: u32,
        mirror: bool,
        canvas: &mut [u8],
    ) -> windows::core::Result<()> {
        let mut tdesc = D3D11_TEXTURE2D_DESC::default();
        unsafe { texture.GetDesc(&mut tdesc) };
        let (e, p, out_view) = self.processor(tdesc.Width, tdesc.Height)?;
        unsafe {
            let idesc = D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC {
                FourCC: 0,
                ViewDimension: D3D11_VPIV_DIMENSION_TEXTURE2D,
                Anonymous: D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC_0 { Texture2D: D3D11_TEX2D_VPIV { MipSlice: 0, ArraySlice: index } },
            };
            let mut in_view = None;
            self.video.CreateVideoProcessorInputView(texture, &e, &idesc, Some(&mut in_view)).map_err(at("input view"))?;

            // fit the upright picture, keeping its shape
            let sideways = turn == 90 || turn == 270;
            let (uw, uh) = if sideways { (h, w) } else { (w, h) };
            let scale = (self.out_w as f64 / uw as f64).min(self.out_h as f64 / uh as f64);
            let tw = ((uw as f64 * scale) as i32 / 2 * 2).max(2);
            let th = ((uh as f64 * scale) as i32 / 2 * 2).max(2);
            let left = (self.out_w as i32 - tw) / 4 * 2;
            let top = (self.out_h as i32 - th) / 4 * 2;
            let src = RECT { left: 0, top: 0, right: w as i32, bottom: h as i32 };
            let dst = RECT { left, top, right: left + tw, bottom: top + th };
            let whole = RECT { left: 0, top: 0, right: self.out_w as i32, bottom: self.out_h as i32 };
            let v = &self.vcontext;
            v.VideoProcessorSetStreamFrameFormat(&p, 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
            v.VideoProcessorSetStreamSourceRect(&p, 0, true, Some(&src));
            v.VideoProcessorSetStreamDestRect(&p, 0, true, Some(&dst));
            v.VideoProcessorSetOutputTargetRect(&p, true, Some(&whole));
            v.VideoProcessorSetStreamColorSpace(&p, 0, &bt709());
            v.VideoProcessorSetOutputColorSpace(&p, &bt709());
            let black = D3D11_VIDEO_COLOR { Anonymous: D3D11_VIDEO_COLOR_0 { YCbCr: D3D11_VIDEO_COLOR_YCbCrA { Y: 16.0 / 255.0, Cb: 0.5, Cr: 0.5, A: 1.0 } } };
            v.VideoProcessorSetOutputBackgroundColor(&p, true, &black);
            let swap = self.sideways.swap;
            let rotation = match turn {
                90 if swap => D3D11_VIDEO_PROCESSOR_ROTATION_270,
                90 => D3D11_VIDEO_PROCESSOR_ROTATION_90,
                180 => D3D11_VIDEO_PROCESSOR_ROTATION_180,
                270 if swap => D3D11_VIDEO_PROCESSOR_ROTATION_90,
                270 => D3D11_VIDEO_PROCESSOR_ROTATION_270,
                _ => D3D11_VIDEO_PROCESSOR_ROTATION_IDENTITY,
            };
            v.VideoProcessorSetStreamRotation(&p, 0, turn != 0, rotation);
            if let Some(v2) = &self.vcontext2 {
                // Where the mirror comes before the turn, a sideways picture flips top to bottom
                // to end up flipped left to right once turned.
                let rows = sideways && self.sideways.flip_rows;
                v2.VideoProcessorSetStreamMirror(&p, 0, mirror, mirror && !rows, mirror && rows);
            }
            let stream = D3D11_VIDEO_PROCESSOR_STREAM {
                Enable: BOOL(1),
                pInputSurface: std::mem::ManuallyDrop::new(in_view),
                ..Default::default()
            };
            let mut streams = [stream];
            let result = v.VideoProcessorBlt(&p, &out_view, 0, &streams);
            std::mem::ManuallyDrop::drop(&mut streams[0].pInputSurface);
            result.map_err(at("blt"))?;

            // back to the CPU: one 1920x1080 frame
            self.context.CopyResource(&self.staging, &self.output);
            let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
            self.context.Map(&self.staging, 0, D3D11_MAP_READ, 0, Some(&mut mapped)).map_err(at("map"))?;
            let pitch = mapped.RowPitch as usize;
            let (ow, oh) = (self.out_w as usize, self.out_h as usize);
            let base = mapped.pData as *const u8;
            for row in 0..oh * 3 / 2 {
                let srcp = std::slice::from_raw_parts(base.add(row * pitch), ow);
                canvas[row * ow..(row + 1) * ow].copy_from_slice(srcp);
            }
            self.context.Unmap(&self.staging, 0);
        }
        Ok(())
    }

    /// An NV12 texture holding `nv12` (w x h), as the decoder would make it.
    pub fn upload(&self, nv12: &[u8], w: u32, h: u32) -> windows::core::Result<ID3D11Texture2D> {
        let desc = D3D11_TEXTURE2D_DESC {
            Width: w,
            Height: h,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_NV12,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_DECODER.0 as u32,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        let init = D3D11_SUBRESOURCE_DATA { pSysMem: nv12.as_ptr() as *const _, SysMemPitch: w, SysMemSlicePitch: 0 };
        let mut t = None;
        unsafe { self.device.CreateTexture2D(&desc, Some(&init), Some(&mut t))? };
        Ok(t.unwrap())
    }
}
