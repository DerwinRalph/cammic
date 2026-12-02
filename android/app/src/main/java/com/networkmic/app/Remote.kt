package com.networkmic.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lets the PC see and change the phone's settings.
 *
 * Phone -> PC: {"t":"settings","mic":{…},"cam":{…}} whenever something changes.
 * PC -> phone: {"t":"set","k":"cam.zoom","v":2.0}; the change then comes back in "settings".
 */
object Remote {
    fun settings(context: Context): JSONObject {
        val mode = Cam.mode.value
        val spec = Cam.spec(mode.front)
        val activeLens = Cam.lenses.value.lastOrNull { it.front == mode.front && Cam.zoom.value >= it.zoom - 0.01f }
        val mic = JSONObject()
            .put("enabled", Mic.enabled.value)
            .put("muted", Mic.muted.value)
            .put("noise_removal", Mic.processing.value == Processing.CLEAN)
            .put("processing", Mic.processing.value.name)
            .put("auto_gain", Mic.autoGain.value.toDouble())
            .put("auto_level", Mic.autoLevel.value)
            .put("gain_db", Mic.gainDb.value.toDouble())
            .put("gain_min", Mic.MIN_GAIN_DB.toDouble())
            .put("gain_max", Mic.MAX_GAIN_DB.toDouble())
            .put("mic", Mic.micKey.value)
            .put("mics", JSONArray((listOf(MicOption(Mic.AUTO, "Automatic")) + Mic.mics(context)).map {
                JSONObject().put("key", it.key).put("label", it.label)
            }))
            .put("call_mode", Mic.callMode.value)
        val cam = JSONObject()
            .put("enabled", Cam.enabled.value)
            .put("permission", context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            .put("error", Cam.error.value ?: "")
            .put("lens", activeLens?.label ?: "")
            .put("lenses", JSONArray(Cam.lenses.value.map { it.label }))
            .put("front", mode.front)
            .put("zoom", Cam.zoom.value.toDouble())
            .put("zoom_min", (spec?.minZoom ?: 1f).toDouble())
            .put("zoom_max", (spec?.maxZoom ?: 1f).toDouble())
            .put("height", mode.height)
            .put("heights", JSONArray(spec?.heights?.keys.orEmpty().sorted()))
            .put("fps", mode.fps)
            .put("fps_options", JSONArray(listOf(30, 60).filter { it == 30 || spec?.supports(mode.height, it) == true }))
            .put("bitrate", Cam.bitrate.value)
            .put("bitrates", JSONArray(Cam.BITRATES))
            .put("hevc", mode.hevc)
            .put("torch", Cam.torch.value)
            .put("has_torch", spec?.hasTorch == true)
            .put("focus_lock", Cam.focusLock.value)
            .put("exposure_lock", Cam.exposureLock.value)
            .put("mirror", Cam.mirror.value)
            .put("rotate", Cam.rotate.value)
            .put("low_light", Cam.lowLight.value)
        spec?.manual?.let { m ->
            cam.put("manual_supported", m.sensor)
                .put("manual", Manual.on.value)
                .put("iso", Manual.iso.value).put("iso_min", m.isoMin).put("iso_max", m.isoMax)
                .put("shutter", Manual.shutter.value).put("shutter_min", m.shutterMin)
                .put("shutter_max", minOf(m.shutterMax, 1_000_000_000L / mode.fps))
                .put("ev", Manual.ev.value).put("ev_min", m.evMin).put("ev_max", m.evMax).put("ev_step", m.evStep.toDouble())
                .put("wb", Manual.whiteBalance.value)
                .put("wbs", JSONArray(m.whiteBalances.map { JSONObject().put("id", it).put("label", ManualSpec.WHITE_BALANCE_NAMES[it]) }))
                .put("focus", Manual.focus.value.toDouble()).put("focus_max", m.focusMax.toDouble())
        }
        return JSONObject().put("t", "settings").put("mic", mic).put("cam", cam)
    }

    /** Applies one change from the PC. Unknown keys and bad values are ignored. */
    fun apply(context: Context, key: String, v: Any?) {
        fun num() = (v as? Number)?.toDouble()
        val mode = Cam.mode.value
        when (key) {
            "mic.enabled" -> (v as? Boolean)?.let { Mic.setEnabled(it) }
            "mic.muted" -> (v as? Boolean)?.let { Mic.muted.value = it }
            "mic.noise_removal" -> (v as? Boolean)?.let { Mic.setProcessing(if (it) Processing.CLEAN else Processing.RAW) }
            "mic.processing" -> Processing.entries.firstOrNull { it.name == v }?.let { Mic.setProcessing(it) }
            "mic.auto_level" -> (v as? Boolean)?.let { Mic.setAutoLevel(it) }
            "mic.gain_db" -> num()?.let { Mic.setGain(it.toFloat().coerceIn(Mic.MIN_GAIN_DB, Mic.MAX_GAIN_DB)) }
            "mic.mic" -> (v as? String)?.let { k -> if (k == Mic.AUTO || Mic.mics(context).any { it.key == k }) Mic.setMic(k) }
            "mic.call_mode" -> (v as? Boolean)?.let { Mic.setCallMode(it) }
            "cam.enabled" -> (v as? Boolean)?.let { on ->
                if (!on) Cam.enabled.value = false
                else if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) Cam.enabled.value = true
                else Cam.error.value = "Allow the camera in CamMic on the phone first"
            }
            "cam.lens" -> Cam.lenses.value.firstOrNull { it.label == v }?.let { Cam.setLens(it) }
            "cam.zoom" -> num()?.let { z ->
                val spec = Cam.spec(mode.front) ?: return
                Cam.zoom.value = z.toFloat().coerceIn(spec.minZoom, spec.maxZoom)
            }
            "cam.height" -> num()?.let { Cam.setMode(mode.copy(height = it.toInt())) }
            "cam.fps" -> num()?.let { Cam.setMode(mode.copy(fps = it.toInt())) }
            "cam.hevc" -> (v as? Boolean)?.let { Cam.setMode(mode.copy(hevc = it)) }
            "cam.bitrate" -> num()?.toInt()?.takeIf { it in Cam.BITRATES }?.let { Cam.setBitrate(it) }
            "cam.torch" -> (v as? Boolean)?.let { Cam.torch.value = it }
            "cam.focus_lock" -> (v as? Boolean)?.let { Cam.focusLock.value = it }
            "cam.exposure_lock" -> (v as? Boolean)?.let { Cam.exposureLock.value = it }
            "cam.mirror" -> (v as? Boolean)?.let { Cam.setMirror(it) }
            "cam.rotate" -> num()?.toInt()?.takeIf { it in listOf(Cam.ROTATE_AUTO, 0, 90, 180, 270) }?.let { Cam.setRotate(it) }
            "cam.low_light" -> (v as? Boolean)?.let { Cam.setLowLight(it) }
            "cam.manual" -> (v as? Boolean)?.let { Manual.setOn(it) }
            "cam.iso" -> num()?.let { Manual.setIso(it.toInt(), Cam.spec(mode.front)?.manual) }
            "cam.shutter" -> num()?.let { Manual.setShutter(it.toLong(), Cam.spec(mode.front)?.manual, mode.fps) }
            "cam.ev" -> num()?.let { Manual.setEv(it.toInt(), Cam.spec(mode.front)?.manual) }
            "cam.wb" -> num()?.let { Manual.setWhiteBalance(it.toInt()) }
            "cam.focus" -> num()?.let { Manual.setFocus(it.toFloat(), Cam.spec(mode.front)?.manual) }
        }
    }
}
