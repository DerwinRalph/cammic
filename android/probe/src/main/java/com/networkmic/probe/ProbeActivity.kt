package com.networkmic.probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Reports which lenses and video encoders this phone lets an ordinary app use.
 * Listed is not the same as usable, so every lens is opened and frames are counted.
 */
class ProbeActivity : Activity() {
    companion object {
        // Survive the activity being recreated: two probes at once would steal the camera from
        // each other and report working lenses as unsupported.
        private val report = StringBuilder()
        private var started = false
        @SuppressLint("StaticFieldLeak") // developer tool; always replaced by the newest activity's view
        @Volatile private var view: TextView? = null
    }

    private val cameraThread = HandlerThread("cam").apply { start() }
    private val handler by lazy { Handler(cameraThread.looper) }
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private val testSize = Size(1280, 720)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val textView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = synchronized(report) { report.toString() }
        }
        view = textView
        val share = Button(this).apply {
            text = "Share report"
            setOnClickListener {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, synchronized(report) { report.toString() }), null))
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(share)
            addView(ScrollView(context).apply { addView(textView) })
        })
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) run()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) run()
        else out("Camera permission denied - nothing to test.")
    }

    private fun run() {
        if (started) return
        started = true
        thread(name = "probe") {
            try {
                out("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                encoders()
                cameras()
            } catch (e: Throwable) {
                out("PROBE FAILED: $e")
            }
            synchronized(report) { File(filesDir, "report.txt").writeText(report.toString()) }
            out("== DONE ==")
        }
    }

    private fun out(line: String) {
        Log.i("NMPROBE", line)
        synchronized(report) { report.appendLine(line) }
        runOnUiThread { view?.append(line + "\n") }
    }

    private fun encoders() {
        out("\n== ENCODERS ==")
        for (codec in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!codec.isEncoder || codec.isAlias) continue
            for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                if (codec.supportedTypes.none { it.equals(mime, true) }) continue
                val caps = codec.getCapabilitiesForType(mime)
                val video = caps.videoCapabilities ?: continue
                val modes = listOf(1280 to 720, 1920 to 1080, 3840 to 2160).joinToString(" ") { (w, h) ->
                    val fps = listOf(30.0, 60.0).filter { video.areSizeAndRateSupported(w, h, it) }
                        .joinToString("/") { it.toInt().toString() }
                    "${h}p:${fps.ifEmpty { "no" }}"
                }
                val enc = caps.encoderCapabilities
                val cbr = enc?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                out("${codec.name} hw=${codec.isHardwareAccelerated} $modes " +
                    "bitrate=${video.bitrateRange} cbr=$cbr")
            }
        }
    }

    private fun cameras() {
        out("\n== CAMERAS ==")
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            describe("camera $id", c)
            val physical = c.physicalCameraIds
            out("  physical lenses: ${physical.ifEmpty { setOf("none") }}")
            out("  zoom: ${c[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]}  " +
                "flash: ${c[CameraCharacteristics.FLASH_INFO_AVAILABLE]}")
            for (p in physical) {
                try {
                    describe("  lens $p", manager.getCameraCharacteristics(p))
                } catch (e: Exception) {
                    out("  lens $p: cannot read ($e)")
                }
            }
            openTest(id, c, physical)
        }
    }

    private fun describe(name: String, c: CameraCharacteristics) {
        val facing = when (c[CameraCharacteristics.LENS_FACING]) {
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            else -> "external"
        }
        val focal = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.joinToString()
        val width = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]?.width
        val fps = c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.joinToString()
        val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
        val sizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
            ?.filter { it.height in listOf(720, 1080, 2160) && it.width * 9 == it.height * 16 }
            ?.joinToString { s ->
                val ns = map.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, s)
                "${s.width}x${s.height}@${if (ns > 0) 1_000_000_000L / ns else 0}"
            }
        out("$name: $facing focal=${focal}mm sensorWidth=${width}mm " +
            "level=${c[CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL]} " +
            "orientation=${c[CameraCharacteristics.SENSOR_ORIENTATION]}")
        out("    sizes: $sizes")
        out("    fps ranges: $fps")
    }

    // ---------- live tests ----------

    private class Seen {
        val frames = AtomicInteger()
        val lens = AtomicReference<String?>()
        val focal = AtomicReference<Float?>()
    }

    private fun openTest(id: String, c: CameraCharacteristics, physical: Set<String>) {
        val device = open(id) ?: return
        try {
            val range = c[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]
            val zooms = if (range == null) listOf(1f) else
                (listOf(range.lower) + listOf(1f, 2f, 3f, 5f).filter { it > range.lower && it < range.upper }).distinct()
            for (z in zooms) stream(device, null, z, "zoom ${z}x")
            for (p in physical) stream(device, p, null, "direct lens $p")
        } finally {
            device.close()
        }
        Thread.sleep(300)
    }

    @SuppressLint("MissingPermission") // run() is only reached once CAMERA is granted
    private fun open(id: String): CameraDevice? {
        val latch = CountDownLatch(1)
        val result = AtomicReference<CameraDevice?>()
        val error = AtomicReference("timed out")
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    result.set(camera)
                    latch.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    error.set("disconnected")
                    camera.close()
                    latch.countDown()
                }

                override fun onError(camera: CameraDevice, code: Int) {
                    error.set("error $code")
                    camera.close()
                    latch.countDown()
                }
            }, handler)
        } catch (e: Exception) {
            out("  OPEN FAILED: $e")
            return null
        }
        latch.await(5, TimeUnit.SECONDS)
        return result.get().also { if (it == null) out("  OPEN FAILED: ${error.get()}") }
    }

    private fun stream(device: CameraDevice, lens: String?, zoom: Float?, label: String) {
        val seen = Seen()
        val reader = ImageReader.newInstance(testSize.width, testSize.height, ImageFormat.YUV_420_888, 3)
        var session: CameraCaptureSession? = null
        try {
            reader.setOnImageAvailableListener({ r ->
                r.acquireLatestImage()?.close()
                seen.frames.incrementAndGet()
            }, handler)
            val config = OutputConfiguration(reader.surface)
            if (lens != null) config.setPhysicalCameraId(lens)
            val ready = CountDownLatch(1)
            val made = AtomicReference<CameraCaptureSession?>()
            device.createCaptureSession(SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, listOf(config), { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        made.set(s)
                        ready.countDown()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) = ready.countDown()
                }))
            ready.await(5, TimeUnit.SECONDS)
            session = made.get()
            if (session == null) {
                out("  $label: NOT SUPPORTED (session refused)")
                return
            }
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(reader.surface)
                if (zoom != null) set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            }.build()
            session.setRepeatingRequest(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                    seen.lens.set(t[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID])
                    seen.focal.set(t[CaptureResult.LENS_FOCAL_LENGTH])
                }
            }, handler)
            Thread.sleep(2000)
            out("  $label: frames=${seen.frames.get()} in 2s activeLens=${seen.lens.get()} focal=${seen.focal.get()}mm")
        } catch (e: Exception) {
            out("  $label: NOT SUPPORTED ($e)")
        } finally {
            session?.close()
            Thread.sleep(150)
            reader.close()
        }
    }
}
