package com.networkmic.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Range
import android.util.Size
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.roundToInt

/** A lens button: a camera and the zoom at which the phone switches to that lens. */
/** A lens to pick. [focusMax] is how close it focuses, in diopters (1 / metres); 0 = fixed focus. */
data class Lens(val label: String, val front: Boolean, val zoom: Float, val focusMax: Float)

/** What one camera can do, as reported by the phone. */
class CameraSpec(
    val id: String,
    val minZoom: Float,
    val maxZoom: Float,
    val hasTorch: Boolean,
    val sensorOrientation: Int,
    val sensorWidth: Int,
    val sensorHeight: Int,
    /** Video heights this camera can stream (16:9), each with its highest frame rate. */
    val heights: Map<Int, Int>,
    private val ranges: List<Range<Int>>,
    val hqNoise: Boolean,
    val hqEdge: Boolean,
    val manual: ManualSpec,
) {
    fun supports(height: Int, rate: Int) =
        (heights[height] ?: 0) >= rate && ranges.any { it.lower == rate && it.upper == rate }

    /** The widest frame-rate range ending at [rate] that stays at or above [floor]: in the dark,
     *  the camera may then expose each frame for longer instead of turning the gain up. */
    fun lowLightRange(rate: Int, floor: Int) =
        ranges.filter { it.upper == rate && it.lower in floor until rate }.minByOrNull { it.lower }

    /** The supported height closest to [wanted], preferring lower. */
    fun nearest(wanted: Int) = heights.keys.minByOrNull { (if (it > wanted) 10_000 else 0) + Math.abs(it - wanted) } ?: 1080
}

/** Settings that need the camera or encoder to be restarted. */
data class VideoMode(val front: Boolean, val height: Int, val fps: Int, val hevc: Boolean) {
    val width get() = height * 16 / 9
}

/** A tap in the preview: where to focus, 0..1 in sensor coordinates. */
class FocusPoint(val x: Float, val y: Float)

/** Camera state shared between the UI and the streaming service. */
object Cam {
    const val AUTO_BITRATE = 0
    const val ROTATE_AUTO = -1
    val BITRATES = listOf(AUTO_BITRATE, 2, 4, 8, 12, 20, 30, 40, 50, 80)
    val HEIGHTS = listOf(720, 1080, 1440, 2160)

    fun heightLabel(h: Int) = if (h == 2160) "4K" else "${h}p"

    val enabled = MutableStateFlow(false)
    val mode = MutableStateFlow(VideoMode(front = false, height = 1080, fps = 30, hevc = false))
    val zoom = MutableStateFlow(1f)
    val bitrate = MutableStateFlow(AUTO_BITRATE)      // Mbps
    val torch = MutableStateFlow(false)
    val focusLock = MutableStateFlow(false)
    val exposureLock = MutableStateFlow(false)
    val mirror = MutableStateFlow(false)
    val rotate = MutableStateFlow(ROTATE_AUTO)
    val lowLight = MutableStateFlow(true)        // let the frame rate drop in the dark
    val focusPoint = MutableStateFlow<FocusPoint?>(null)

    /**
     * The preview is drawn into a texture that outlives the view showing it. The camera keeps it
     * configured all the time and simply stops drawing while nothing is visible, because adding
     * or removing an output makes the camera stop for a moment.
     */
    val previewVisible = MutableStateFlow(false)
    val previewTexture: SurfaceTexture by lazy { SurfaceTexture(false) }

    val live = MutableStateFlow(false)                // the camera is delivering frames
    val hot = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val stats = MutableStateFlow("")
    @Volatile var measuredFps = 0f
    @Volatile var measuredMbps = 0f

    val lenses = MutableStateFlow<List<Lens>>(emptyList())
    private var back: CameraSpec? = null
    private var front: CameraSpec? = null
    private var prefs: SharedPreferences? = null

    fun spec(isFront: Boolean) = if (isFront) front else back

    /** The cameras were read with camera permission. Without it Android hides some details,
     *  such as how close each lens can focus, so they are read again once it is granted. */
    private var complete = false

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return refresh(context)
        val p = context.applicationContext.getSharedPreferences("cam", Context.MODE_PRIVATE)
        prefs = p
        Manual.load(p)
        readCameras(context)
        val isFront = (p.getBoolean("front", false) && front != null) || back == null
        mode.value = fit(VideoMode(isFront, p.getInt("height", 1080), p.getInt("fps", 30), p.getBoolean("hevc", false)))
        lowLight.value = p.getBoolean("lowLight", true)
        bitrate.value = p.getInt("bitrate", AUTO_BITRATE).takeIf { it in BITRATES } ?: AUTO_BITRATE
        // Mirrored unless switched off; a new key, so everyone starts mirrored once
        mirror.value = p.getBoolean("mirror2", true)
        rotate.value = p.getInt("rotate", ROTATE_AUTO).takeIf { it in listOf(ROTATE_AUTO, 0, 90, 180, 270) } ?: ROTATE_AUTO
        zoom.value = 1f
    }

    /** Reads the cameras again if they were read before camera permission was granted. */
    @Synchronized
    fun refresh(context: Context) {
        if (complete || prefs == null || !hasPermission(context)) return
        readCameras(context)
        mode.value = fit(mode.value)
    }

    private fun hasPermission(context: Context) =
        context.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun readCameras(context: Context) {
        complete = hasPermission(context)
        back = null
        front = null
        try {
            findCameras(context.getSystemService(CameraManager::class.java))
        } catch (e: Exception) {
            Log.w("CamMic", "cannot list cameras", e)
        }
    }

    private fun findCameras(manager: CameraManager) {
        val found = ArrayList<Lens>()
        // The first camera facing each way is the main one; the others are parts of it.
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            val facing = c[CameraCharacteristics.LENS_FACING]
            val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT
            if (!isFront && facing != CameraCharacteristics.LENS_FACING_BACK) continue
            if (spec(isFront) != null) continue
            val zooms = c[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]
            val array = c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]
            val spec = CameraSpec(
                id, zooms?.lower ?: 1f, zooms?.upper ?: 1f,
                c[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true,
                c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90,
                array?.width() ?: 4000, array?.height() ?: 3000,
                videoHeights(c),
                c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty().toList(),
                c[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]?.contains(
                    CameraCharacteristics.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true,
                c[CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES]?.contains(CameraCharacteristics.EDGE_MODE_HIGH_QUALITY) == true,
                ManualSpec.of(c),
            )
            if (isFront) {
                front = spec
                found += Lens("Front", true, 1f, spec.manual.focusMax)
            } else {
                back = spec
                found += backLenses(manager, c, spec)
            }
        }
        lenses.value = found.sortedWith(compareBy({ it.front }, { it.zoom }))
    }

    /** Each 16:9 height that both the camera and an encoder can do, with its best frame rate. */
    private fun videoHeights(c: CameraCharacteristics): Map<Int, Int> {
        val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return mapOf(1080 to 30)
        val sizes = map.getOutputSizes(SurfaceTexture::class.java).orEmpty().toSet()
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            it.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in it.supportedTypes
        }
        fun encodable(s: Size, fps: Int) = encoders.any {
            try {
                // The size must be allowed; 60 fps must also be within the encoder's stated range.
                val v = it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
                v != null && v.isSizeSupported(s.width, s.height) &&
                    (fps <= 30 || v.getSupportedFrameRatesFor(s.width, s.height).upper >= fps)
            } catch (e: Exception) {
                false
            }
        }
        val found = HashMap<Int, Int>()
        for (h in HEIGHTS) {
            val size = Size(h * 16 / 9, h)
            if (size !in sizes) continue
            val frame = map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
            val most = if (frame > 0) 1e9 / frame else 30.0
            listOf(60, 30).firstOrNull { it <= most + 1 && encodable(size, it) }?.let { found[h] = it }
        }
        Log.i("CamMic", "video sizes: camera ${sizes.filter { it.width * 9 == it.height * 16 }}, usable $found")
        return found.ifEmpty { mapOf(1080 to 30) }
    }

    /** The closest mode this phone can do. */
    private fun fit(m: VideoMode): VideoMode {
        val spec = spec(m.front) ?: return m
        val h = if (m.height in spec.heights) m.height else spec.nearest(m.height)
        val fps = if (spec.supports(h, m.fps)) m.fps else 30
        return m.copy(height = h, fps = fps)
    }

    /** The zoom at which each back lens takes over, from its field of view next to the main lens's. */
    private fun backLenses(manager: CameraManager, main: CameraCharacteristics, spec: CameraSpec): List<Lens> {
        fun reach(c: CameraCharacteristics): Float? {
            val f = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: return null
            val w = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]?.width ?: return null
            return f / w
        }
        // The combined camera reports one focus range for all its lenses; each lens has its own
        // (the ultrawide usually cannot focus at all).
        fun focus(c: CameraCharacteristics) = c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
        val base = reach(main) ?: return listOf(Lens("1x", false, 1f, spec.manual.focusMax))
        val zooms = sortedMapOf(1f to spec.manual.focusMax)
        for (id in main.physicalCameraIds) {
            val c = try {
                manager.getCameraCharacteristics(id)
            } catch (e: Exception) {
                null
            } ?: continue
            val ratio = reach(c)?.div(base) ?: continue
            when {
                ratio < 0.9f -> zooms[spec.minZoom] = focus(c)
                ratio > 1.3f -> zooms[ratio.roundToInt().toFloat().coerceAtMost(spec.maxZoom)] = focus(c)
                else -> zooms[1f] = focus(c)
            }
        }
        return zooms.map { (z, f) ->
            val shown = if (z == z.roundToInt().toFloat()) "${z.roundToInt()}x" else "%.1fx".format(z)
            Lens(shown, false, z, f)
        }
    }

    private fun save() {
        val m = mode.value
        prefs?.edit()?.putBoolean("front", m.front)?.putInt("height", m.height)?.putInt("fps", m.fps)
            ?.putBoolean("hevc", m.hevc)?.putInt("bitrate", bitrate.value)
            ?.putBoolean("mirror2", mirror.value)?.putInt("rotate", rotate.value)
            ?.putBoolean("lowLight", lowLight.value)?.apply()
    }

    fun setMode(m: VideoMode) {
        if (m.front != mode.value.front) {
            torch.value = false
            focusLock.value = false
            exposureLock.value = false
            focusPoint.value = null
        }
        mode.value = fit(m)
        save()
    }

    /** The lens in use: the last one whose zoom has been reached. */
    fun activeLens(): Lens? = lenses.value.lastOrNull { it.front == mode.value.front && zoom.value >= it.zoom - 0.01f }

    /** How close the lens in use can focus, in diopters; 0 = it cannot be focused. */
    fun focusMax(): Float = activeLens()?.focusMax ?: spec(mode.value.front)?.manual?.focusMax ?: 0f

    fun setLens(lens: Lens) {
        zoom.value = lens.zoom
        setMode(mode.value.copy(front = lens.front))
    }

    fun setBitrate(mbps: Int) {
        bitrate.value = mbps
        save()
    }

    fun setMirror(on: Boolean) {
        mirror.value = on
        save()
    }

    fun setLowLight(on: Boolean) {
        lowLight.value = on
        save()
    }

    fun setRotate(degrees: Int) {
        rotate.value = degrees
        save()
    }
}
