package com.networkmic.app

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap

enum class Processing(val label: String, val source: Int, val hint: String) {
    VOICE(
        "Voice call", MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        "Phone-call processing: echo cancelling and noise suppression. The phone treats this " +
            "like a call, so One UI's Mic mode in the quick panel should apply here."
    ),
    STANDARD(
        "Standard", MediaRecorder.AudioSource.MIC,
        "The phone's normal recording tuning, with light processing."
    ),
    RAW(
        "Raw", MediaRecorder.AudioSource.UNPROCESSED,
        "No processing. Most natural sound, but quieter and it keeps room noise."
    ),
}

data class PcInfo(val id: String, val name: String, val ip: String)
data class MicOption(val key: String, val label: String)

/** State shared between the UI and the streaming service. */
object Mic {
    const val AUTO = "auto"
    const val MIN_GAIN_DB = -20f
    const val MAX_GAIN_DB = 30f

    val running = MutableStateFlow(false)
    val muted = MutableStateFlow(false)
    val connectedPc = MutableStateFlow<String?>(null)
    val pending = MutableStateFlow<PcInfo?>(null)
    val level = MutableStateFlow(0f)
    val error = MutableStateFlow<String?>(null)

    val gainDb = MutableStateFlow(0f)
    val autoLevel = MutableStateFlow(false)
    val micKey = MutableStateFlow(AUTO)
    val processing = MutableStateFlow(Processing.VOICE)

    private var prefs: SharedPreferences? = null
    private val trusted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val denied: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("mic", Context.MODE_PRIVATE)
        prefs = p
        gainDb.value = p.getFloat("gainDb", 0f).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        autoLevel.value = p.getBoolean("autoLevel", false)
        micKey.value = p.getString("micKey", AUTO) ?: AUTO
        processing.value = Processing.entries.firstOrNull { it.name == p.getString("processing", null) }
            ?: Processing.VOICE
        trusted += p.getStringSet("trusted", emptySet()) ?: emptySet()
    }

    fun setGain(db: Float) {
        gainDb.value = db
        prefs?.edit()?.putFloat("gainDb", db)?.apply()
    }

    fun setAutoLevel(on: Boolean) {
        autoLevel.value = on
        prefs?.edit()?.putBoolean("autoLevel", on)?.apply()
    }

    fun setMic(key: String) {
        micKey.value = key
        prefs?.edit()?.putString("micKey", key)?.apply()
    }

    fun setProcessing(p: Processing) {
        processing.value = p
        prefs?.edit()?.putString("processing", p.name)?.apply()
    }

    fun isTrusted(id: String) = id in trusted
    fun isDenied(id: String) = id in denied

    fun allow(pc: PcInfo) {
        trusted += pc.id
        prefs?.edit()?.putStringSet("trusted", trusted.toSet())?.apply()
        pending.value = null
    }

    /** Denied only until the app is restarted, so a mis-tap is easy to undo. */
    fun deny(pc: PcInfo) {
        denied += pc.id
        pending.value = null
    }

    fun forgetPcs() {
        trusted.clear()
        denied.clear()
        prefs?.edit()?.remove("trusted")?.apply()
    }

    private fun inputs(context: Context): List<AudioDeviceInfo> =
        context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }

    private fun keyOf(d: AudioDeviceInfo) = "${d.type}:${d.address}"

    fun mics(context: Context): List<MicOption> = inputs(context).map { d ->
        val label = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> when (d.address) {
                "bottom" -> "Phone mic — bottom"
                "back" -> "Phone mic — top / back"
                "" -> "Phone mic"
                else -> "Phone mic — ${d.address}"
            }
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset mic"
            else -> "USB mic — ${d.productName}"
        }
        MicOption(keyOf(d), label)
    }

    /** Null means "let the phone choose". */
    fun findDevice(context: Context, key: String): AudioDeviceInfo? =
        if (key == AUTO) null else inputs(context).firstOrNull { keyOf(it) == key }
}
