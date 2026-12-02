package com.networkmic.app

import android.content.SharedPreferences
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import kotlinx.coroutines.flow.MutableStateFlow

/** What a camera allows to be set by hand. */
class ManualSpec(
    val sensor: Boolean,            // ISO and shutter speed can be set
    val isoMin: Int,
    val isoMax: Int,
    val shutterMin: Long,           // ns
    val shutterMax: Long,
    val evMin: Int,                 // exposure compensation, in steps
    val evMax: Int,
    val evStep: Float,              // EV per step
    val focusMax: Float,            // diopters: the closest focus is 1 / focusMax metres; 0 = fixed focus
    val whiteBalances: List<Int>,   // CONTROL_AWB_MODE values
) {
    companion object {
        fun of(c: CameraCharacteristics): ManualSpec {
            val caps = c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
            val iso = c[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]
            val exposure = c[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]
            val ev = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]
            val step = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]
            return ManualSpec(
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps && iso != null && exposure != null,
                iso?.lower ?: 100, iso?.upper ?: 3200,
                exposure?.lower ?: 100_000L, exposure?.upper ?: 100_000_000L,
                ev?.lower ?: 0, ev?.upper ?: 0, step?.toFloat() ?: 1f / 3,
                c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f,
                (c[CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES] ?: IntArray(0)).filter { it in WHITE_BALANCE_NAMES }
                    .sortedBy { WHITE_BALANCE_ORDER.indexOf(it) },
            )
        }

        val WHITE_BALANCE_NAMES = mapOf(
            CameraMetadata.CONTROL_AWB_MODE_AUTO to "Auto",
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "Daylight",
            CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy",
            CameraMetadata.CONTROL_AWB_MODE_SHADE to "Shade",
            CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "Indoor (warm bulbs)",
            CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT to "Warm fluorescent",
            CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescent",
            CameraMetadata.CONTROL_AWB_MODE_TWILIGHT to "Twilight",
        )
        private val WHITE_BALANCE_ORDER = WHITE_BALANCE_NAMES.keys.toList()
    }
}

/**
 * Manual camera settings, shared by the phone's screen, the PC and the camera engine.
 * Exposure compensation, white balance and focus work with or without manual mode;
 * ISO and shutter speed apply only while [on].
 */
object Manual {
    val on = MutableStateFlow(false)
    val iso = MutableStateFlow(400)
    val shutter = MutableStateFlow(16_666_666L)       // ns
    val ev = MutableStateFlow(0)                      // steps
    val whiteBalance = MutableStateFlow(CameraMetadata.CONTROL_AWB_MODE_AUTO)
    val focus = MutableStateFlow(-1f)                 // diopters; below 0 = automatic

    // what the camera is actually doing, for showing next to the controls
    @Volatile var liveIso = 0
    @Volatile var liveShutter = 0L
    @Volatile var liveFocus = 0f

    private var prefs: SharedPreferences? = null

    fun load(p: SharedPreferences) {
        prefs = p
        on.value = p.getBoolean("manual", false)
        iso.value = p.getInt("iso", 400)
        shutter.value = p.getLong("shutter", 16_666_666L)
        ev.value = p.getInt("ev", 0)
        whiteBalance.value = p.getInt("wb", CameraMetadata.CONTROL_AWB_MODE_AUTO)
        focus.value = p.getFloat("focus", -1f)
    }

    private fun save() {
        prefs?.edit()?.putBoolean("manual", on.value)?.putInt("iso", iso.value)?.putLong("shutter", shutter.value)
            ?.putInt("ev", ev.value)?.putInt("wb", whiteBalance.value)?.putFloat("focus", focus.value)?.apply()
    }

    /** Turning manual on starts from what the camera was doing automatically, so nothing jumps. */
    fun setOn(value: Boolean) {
        if (value && !on.value) {
            if (liveIso > 0) iso.value = liveIso
            if (liveShutter > 0) shutter.value = liveShutter
        }
        on.value = value
        save()
    }

    fun setIso(v: Int, spec: ManualSpec?) {
        iso.value = spec?.let { v.coerceIn(it.isoMin, it.isoMax) } ?: v
        save()
    }

    /** The longest shutter time is one frame. */
    fun setShutter(ns: Long, spec: ManualSpec?, fps: Int) {
        val longest = 1_000_000_000L / fps
        shutter.value = spec?.let { ns.coerceIn(it.shutterMin, minOf(it.shutterMax, longest)) } ?: ns
        save()
    }

    fun setEv(v: Int, spec: ManualSpec?) {
        ev.value = spec?.let { v.coerceIn(it.evMin, it.evMax) } ?: v
        save()
    }

    fun setWhiteBalance(mode: Int) {
        if (mode in ManualSpec.WHITE_BALANCE_NAMES) whiteBalance.value = mode
        save()
    }

    /** Below 0 is automatic focus. */
    fun setFocus(diopters: Float, spec: ManualSpec?) {
        focus.value = if (diopters < 0 || spec == null || spec.focusMax <= 0f) -1f else diopters.coerceIn(0f, spec.focusMax)
        save()
    }

    /** "1/60 s", "1/8000 s", "0.3 s". */
    fun shutterText(ns: Long): String =
        if (ns >= 250_000_000L) "%.1f s".format(ns / 1e9) else "1/%d s".format(Math.round(1e9 / ns))

    /** "Infinity" or "35 cm". */
    fun focusText(diopters: Float): String =
        if (diopters <= 0.01f) "Infinity" else if (diopters < 1f) "%.1f m".format(1 / diopters) else "%d cm".format(Math.round(100 / diopters))
}
