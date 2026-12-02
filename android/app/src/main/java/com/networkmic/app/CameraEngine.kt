package com.networkmic.app

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.util.Log
import android.util.Range
import android.view.OrientationEventListener
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Runs the camera and the hardware encoder. Everything happens on one thread; [update] compares
 * what is wanted (from [Cam]) with what is running and changes only what differs.
 *
 * [onFrame] gets complete packets: type 2, flags (1 = key frame, 2 = HEVC), u64 capture time in
 * microseconds, then the frame. Key frames carry their parameter sets, so decoding can start at any.
 * [onInfo] is called when the picture's orientation or settings change.
 */
class CameraEngine(
    private val context: Context,
    private val onFrame: (packet: ByteArray, key: Boolean) -> Unit,
    private val onInfo: () -> Unit,
) {
    private companion object {
        const val TAG = "CamMic"
        const val RETRY_MS = 1500L
        const val TICK_MS = 1000L
        const val FOCUS_HOLD_MS = 4000L
        const val MIN_AUTO = 2_000_000
        const val LINGER_MS = 8000L            // ride out a short disconnect without stopping the camera
    }

    private val thread = HandlerThread("cm-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val manager = context.getSystemService(CameraManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)

    @Volatile private var wanted = false              // a PC is connected
    @Volatile private var closed = false
    @Volatile var rotation = 0                        // clockwise turn that makes the picture upright
        private set

    // what is running; camera thread only
    private var device: CameraDevice? = null
    private var opening = false
    private var session: CameraCaptureSession? = null
    private var running: VideoMode? = null
    private var preview: Surface? = null
    private var encoder: MediaCodec? = null
    private var input: Surface? = null
    private var generation = 0                        // callbacks from an older camera are ignored
    private var parameterSets = ByteArray(0)
    private var currentBitrate = 0
    private var lastCongestion = 0L
    private var appliedFocus: FocusPoint? = null
    private var appliedLock = false
    private var deviceDegrees = 0
    private var framesSent = 0
    private var bytesSent = 0L
    private var lastTick = System.nanoTime()

    private val orientation = object : OrientationEventListener(context) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN) return
            // Hysteresis: turn only when clearly past the halfway point.
            var off = Math.abs(degrees - deviceDegrees)
            if (off > 180) off = 360 - off
            if (off > 60) {
                deviceDegrees = (degrees + 45) / 90 * 90 % 360
                handler.post { updateRotation() }
            }
        }
    }

    private val thermal = PowerManager.OnThermalStatusChangedListener { status ->
        Cam.hot.value = status >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private val tick = object : Runnable {
        override fun run() {
            if (closed) return
            onTick()
            handler.postDelayed(this, TICK_MS)
        }
    }

    init {
        power.addThermalStatusListener(context.mainExecutor, thermal)
        handler.post {
            if (orientation.canDetectOrientation()) orientation.enable()
            handler.post(tick)
        }
    }

    fun setWanted(on: Boolean) {
        handler.post {
            handler.removeCallbacks(linger)
            if (closed) return@post
            if (on) {
                wanted = true
                apply()
                requestKeyFrame()
            } else handler.postDelayed(linger, LINGER_MS)
        }
    }

    private val linger = Runnable {
        wanted = false
        if (!closed) apply()
    }

    fun update() {
        handler.post { if (!closed) apply() }
    }

    fun requestKeyFrame() {
        handler.post {
            tryCodec { it.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
        }
    }

    /** The network cannot keep up: send less. */
    fun congested() {
        handler.post {
            val now = System.nanoTime()
            if (now - lastCongestion < 700_000_000L) return@post
            lastCongestion = now
            if (Cam.bitrate.value == Cam.AUTO_BITRATE)
                setBitrate((currentBitrate * 0.7).toInt().coerceAtLeast(MIN_AUTO))
        }
    }

    fun close() {
        closed = true
        power.removeThermalStatusListener(thermal)
        handler.post {
            orientation.disable()
            handler.removeCallbacks(tick)
            handler.removeCallbacks(linger)
            stop()
            thread.quitSafely()
        }
    }

    // ---------- deciding what to run ----------

    private fun target(): VideoMode? {
        if (!Cam.enabled.value || !(wanted || Cam.previewVisible.value)) return null
        val m = Cam.mode.value
        return if (Cam.hot.value) m.copy(fps = 30) else m
    }

    private fun apply() {
        updateRotation()
        val want = target()
        if (want == null) {
            if (running != null || opening) stop()
            return
        }
        if (want != running) {
            stop()
            start(want)
        } else {
            repeat()
            if (Cam.bitrate.value != Cam.AUTO_BITRATE || Cam.hot.value) setBitrate(startBitrate(want))
        }
    }

    private fun stop() {
        generation++
        opening = false
        running = null
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Exception) {
        }
        device = null
        try {
            encoder?.stop()
        } catch (_: Exception) {
        }
        encoder?.release()
        encoder = null
        input?.release()
        input = null
        preview?.release()
        preview = null
        parameterSets = ByteArray(0)
        appliedFocus = null
        appliedLock = false
        Cam.live.value = false
        Cam.stats.value = ""
        Cam.measuredFps = 0f
        Cam.measuredMbps = 0f
    }

    private fun fail(message: String, e: Exception? = null) {
        Log.w(TAG, message, e)
        stop()
        Cam.error.value = message
        handler.postDelayed({ if (!closed) apply() }, RETRY_MS)
    }

    @SuppressLint("MissingPermission") // the camera can only be enabled once CAMERA is granted
    private fun start(mode: VideoMode) {
        Cam.refresh(context)
        val spec = Cam.spec(mode.front) ?: run {
            Cam.error.value = "This phone has no such camera"
            return
        }
        running = mode
        opening = true
        val mine = ++generation
        try {
            startEncoder(mode, mine)
        } catch (e: Exception) {
            if (mode.hevc) {
                // Fall back rather than leave the user without a picture.
                Cam.setMode(Cam.mode.value.copy(hevc = false))
            }
            fail("Could not start the video encoder", e)
            return
        }
        try {
            manager.openCamera(spec.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (mine != generation) return camera.close()
                    opening = false
                    device = camera
                    createSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (mine == generation) fail("Another app is using the camera")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (mine == generation) fail("The camera stopped (error $error)")
                }
            }, handler)
        } catch (e: Exception) {
            fail("Could not open the camera", e)
        }
    }

    // ---------- encoder ----------

    private fun startBitrate(mode: VideoMode): Int {
        val chosen = Cam.bitrate.value
        val base = when {
            mode.height >= 2160 -> 35_000_000
            mode.height >= 1440 -> 20_000_000
            mode.height >= 1080 -> 12_000_000
            else -> 6_000_000
        }
        var bits = if (chosen != Cam.AUTO_BITRATE) chosen * 1_000_000 else {
            val rated = if (mode.fps > 30) base * 3 / 2 else base
            if (mode.hevc) rated * 3 / 4 else rated
        }
        if (Cam.hot.value) bits = bits.coerceAtMost(maxOf(6_000_000, base / 2))
        return bits
    }

    private fun startEncoder(mode: VideoMode, mine: Int) {
        val mime = if (mode.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, mode.width, mode.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, startBitrate(mode))
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        val codec = MediaCodec.createEncoderByType(mime)
        encoder = codec
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (mine != generation) return
                try {
                    c.getOutputBuffer(index)?.let { encoded(it, info, mode.hevc) }
                    c.releaseOutputBuffer(index, false)
                } catch (e: IllegalStateException) {
                    fail("The video encoder stopped", e)
                }
            }

            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                if (mine == generation) fail("The video encoder stopped", e)
            }

            override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) = Unit
        }, handler)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        input = codec.createInputSurface()
        codec.start()
        currentBitrate = startBitrate(mode)
    }

    private fun encoded(buffer: ByteBuffer, info: MediaCodec.BufferInfo, hevc: Boolean) {
        buffer.position(info.offset).limit(info.offset + info.size)
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            parameterSets = ByteArray(info.size).also { buffer.get(it) }
            return
        }
        if (info.size == 0) return
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        val extra = if (key) parameterSets else ByteArray(0)
        val packet = ByteArray(10 + extra.size + info.size)
        ByteBuffer.wrap(packet).put(2).put(((if (key) 1 else 0) or (if (hevc) 2 else 0)).toByte())
            .putLong(info.presentationTimeUs).put(extra).put(buffer)
        framesSent++
        bytesSent += packet.size
        if (!Cam.live.value) {
            Cam.live.value = true
            Cam.error.value = null
        }
        if (wanted) onFrame(packet, key)
    }

    private inline fun tryCodec(block: (MediaCodec) -> Unit) {
        try {
            encoder?.let(block)
        } catch (_: IllegalStateException) {
        }
    }

    private fun setBitrate(bits: Int) {
        if (bits == currentBitrate || encoder == null) return
        currentBitrate = bits
        tryCodec { it.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bits) }) }
    }

    private fun onTick() {
        val now = System.nanoTime()
        val seconds = (now - lastTick) / 1e9
        lastTick = now
        val mode = running
        if (mode != null && Cam.live.value) {
            Cam.measuredFps = (framesSent / seconds).toFloat()
            Cam.measuredMbps = (bytesSent * 8 / seconds / 1e6).toFloat()
            Cam.stats.value = "${Cam.heightLabel(mode.height)}  %.0f fps  %.1f Mbps".format(Cam.measuredFps, Cam.measuredMbps)
            if (framesSent == 0) Cam.live.value = false
            // Auto: creep back up after ten quiet seconds, to at most twice the starting point.
            if (Cam.bitrate.value == Cam.AUTO_BITRATE && now - lastCongestion > 10_000_000_000L && wanted) {
                val ceiling = startBitrate(mode) * (if (Cam.hot.value) 1 else 2)
                if (currentBitrate < ceiling) setBitrate((currentBitrate * 1.08).toInt().coerceAtMost(ceiling))
            }
        }
        framesSent = 0
        bytesSent = 0
    }

    // ---------- camera ----------

    private fun createSession() {
        val camera = device ?: return
        val encoderSurface = input ?: return
        val mine = generation
        val mode = running ?: return
        session = null
        appliedFocus = null
        Cam.previewTexture.setDefaultBufferSize(mode.width, mode.height)
        val shown = Surface(Cam.previewTexture)
        preview?.release()
        preview = shown
        val outputs = listOf(encoderSurface, shown).map { OutputConfiguration(it) }
        try {
            camera.createCaptureSession(SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (mine != generation) return
                        session = s
                        repeat()
                        requestKeyFrame()
                        onInfo()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (mine == generation) fail("The camera refused these settings")
                    }
                }))
        } catch (e: Exception) {
            fail("Could not start the camera", e)
        }
    }

    private fun request(camera: CameraDevice, mode: VideoMode, spec: CameraSpec): CaptureRequest.Builder =
        camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(input!!)
            if (Cam.previewVisible.value) preview?.let { addTarget(it) }
            // Low light: the frame rate may fall (to 15, or 30 at 60 fps) so exposure can grow before gain does.
            val stretch = if (Cam.lowLight.value) spec.lowLightRange(mode.fps, if (mode.fps > 30) 30 else 15) else null
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, stretch ?: Range(mode.fps, mode.fps))
            // The better noise reduction and sharpening, where they do not cost frames.
            if (mode.fps <= 30 && mode.height <= 1440) {
                if (spec.hqNoise) set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                if (spec.hqEdge) set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            }
            set(CaptureRequest.CONTROL_ZOOM_RATIO, Cam.zoom.value.coerceIn(spec.minZoom, spec.maxZoom))
            set(CaptureRequest.CONTROL_AE_LOCK, Cam.exposureLock.value)
            // manual settings: white balance and exposure compensation always; ISO and shutter in manual mode
            val m = spec.manual
            set(CaptureRequest.CONTROL_AWB_MODE, Manual.whiteBalance.value)
            if (Manual.on.value && m.sensor) {
                val frame = 1_000_000_000L / mode.fps
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_SENSITIVITY, Manual.iso.value.coerceIn(m.isoMin, m.isoMax))
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, Manual.shutter.value.coerceIn(m.shutterMin, minOf(m.shutterMax, frame)))
                set(CaptureRequest.SENSOR_FRAME_DURATION, frame)
            } else if (m.evMax > m.evMin) {
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, Manual.ev.value.coerceIn(m.evMin, m.evMax))
            }
            if (spec.hasTorch) set(CaptureRequest.FLASH_MODE,
                if (Cam.torch.value) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
            val point = Cam.focusPoint.value
            val focusMax = Cam.focusMax()
            if (Manual.focus.value >= 0f && focusMax > 0f) {
                // manual focus: a fixed distance, and taps on the preview do not refocus
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, Manual.focus.value.coerceIn(0f, focusMax))
                return@apply
            }
            if (point != null || Cam.focusLock.value) set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            if (point != null) {
                val area = arrayOf(region(point, spec))
                set(CaptureRequest.CONTROL_AF_REGIONS, area)
                if (!Cam.exposureLock.value) set(CaptureRequest.CONTROL_AE_REGIONS, area)
            }
        }

    private fun region(p: FocusPoint, spec: CameraSpec): MeteringRectangle {
        val size = minOf(spec.sensorWidth, spec.sensorHeight) / 8
        val x = (p.x * spec.sensorWidth - size / 2).toInt().coerceIn(0, spec.sensorWidth - size - 1)
        val y = (p.y * spec.sensorHeight - size / 2).toInt().coerceIn(0, spec.sensorHeight - size - 1)
        return MeteringRectangle(x, y, size, size, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    private fun repeat() {
        val s = session ?: return
        val camera = device ?: return
        val mode = running ?: return
        val spec = Cam.spec(mode.front) ?: return
        try {
            val builder = request(camera, mode, spec)
            s.setRepeatingRequest(builder.build(), capture, handler)
            val point = Cam.focusPoint.value
            val lock = Cam.focusLock.value
            if ((point != null && point !== appliedFocus) || (lock && !appliedLock)) {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                s.capture(builder.build(), null, handler)
            }
            if (point != null && point !== appliedFocus && !lock) {
                // Go back to continuous focus after a while, unless focus is locked by then.
                handler.postDelayed({
                    if (!Cam.focusLock.value && Cam.focusPoint.value === point) Cam.focusPoint.value = null
                }, FOCUS_HOLD_MS)
            }
            appliedFocus = point
            appliedLock = lock
        } catch (e: Exception) {
            // The session can be closing under us; a real failure reports through its callbacks.
            Log.w(TAG, "camera request failed", e)
        }
    }

    private val capture = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
            activeLens = t[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID]
            t[CaptureResult.SENSOR_SENSITIVITY]?.let { Manual.liveIso = it }
            t[CaptureResult.SENSOR_EXPOSURE_TIME]?.let { Manual.liveShutter = it }
            t[CaptureResult.LENS_FOCUS_DISTANCE]?.let { Manual.liveFocus = it }
        }
    }

    @Volatile var activeLens: String? = null
        private set

    // ---------- orientation ----------

    private fun updateRotation() {
        val front = Cam.mode.value.front
        val sensor = Cam.spec(front)?.sensorOrientation ?: 90
        val manual = Cam.rotate.value
        val turn = if (manual != Cam.ROTATE_AUTO) manual
        else (sensor + (if (front) -deviceDegrees else deviceDegrees) + 360) % 360
        if (turn != rotation) {
            rotation = turn
            onInfo()
        }
    }
}
