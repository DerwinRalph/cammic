package com.networkmic.app

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import android.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * How the sound is cleaned. Close and Distance both use the phone's call processing, which
 * removes background noise with several mics at once; Distance then makes up for the distance:
 * louder, and a lift above 2.5 kHz, where a far voice loses its clarity.
 */
enum class Processing(
    val label: String,
    val source: Int,
    val hint: String,
    val tone: List<Pair<Float, Float>>,  // high shelves: corner Hz to dB
    val extraDb: Float,
) {
    VOICE(
        "Close", MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        "Noise removal for when the phone is right in front of you.", emptyList(), 0f,
    ),
    // +4 dB of clarity from 2.5 kHz, eased back above 9 kHz so "s" sounds stay soft
    DISTANCE(
        "Distance", MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        "The same noise removal, louder and clearer, for a phone on a stand an arm's length or more away.",
        listOf(2500f to 4f, 9000f to -4f), 9f,
    ),
    RAW(
        "Natural", MediaRecorder.AudioSource.UNPROCESSED,
        "No processing at all, for music or instruments. Keeps every sound in the room.", emptyList(), 0f,
    );

    val callProcessing get() = source == MediaRecorder.AudioSource.VOICE_COMMUNICATION
}

/** A PC asking to pair. The user compares [code] with the one on the PC. */
class PairRequest(val name: String, val ip: String, val code: String) {
    private val answer = CompletableFuture<Boolean>()

    fun answer(ok: Boolean) = answer.complete(ok)

    fun await(seconds: Long): Boolean = try {
        answer.get(seconds, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        false
    }
}

data class MicOption(val key: String, val label: String)

/** State shared between the UI and the streaming service. */
object Mic {
    const val AUTO = "auto"
    const val MIN_GAIN_DB = -20f
    const val MAX_GAIN_DB = 30f

    val running = MutableStateFlow(false)
    val enabled = MutableStateFlow(true)
    val muted = MutableStateFlow(false)
    val connectedPc = MutableStateFlow<String?>(null)
    val pending = MutableStateFlow<PairRequest?>(null)
    val level = MutableStateFlow(0f)
    val error = MutableStateFlow<String?>(null)

    val gainDb = MutableStateFlow(0f)
    val autoLevel = MutableStateFlow(false)
    val callMode = MutableStateFlow(false)
    val micKey = MutableStateFlow(AUTO)
    val processing = MutableStateFlow(Processing.VOICE)

    private var prefs: SharedPreferences? = null
    private val pairs = ConcurrentHashMap<String, Secure.Paired>()
    var phoneId = ""
        private set

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("mic", Context.MODE_PRIVATE)
        prefs = p
        gainDb.value = p.getFloat("gainDb", 0f).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        autoLevel.value = p.getBoolean("autoLevel", false)
        callMode.value = p.getBoolean("callMode", false)
        enabled.value = p.getBoolean("enabled", true)
        micKey.value = p.getString("micKey", AUTO) ?: AUTO
        processing.value = Processing.entries.firstOrNull { it.name == p.getString("processing", null) }
            ?: Processing.VOICE
        phoneId = p.getString("phoneId", null) ?: Secure.randomBytes(8)
            .joinToString("") { "%02x".format(it) }.also { p.edit().putString("phoneId", it).apply() }
        // Each entry is: PC id, key, PC name.
        for (entry in p.getStringSet("pairs", emptySet()) ?: emptySet()) {
            val parts = entry.split('|', limit = 3)
            if (parts.size == 3) pairs[parts[0]] =
                Secure.Paired(parts[0], parts[2], Base64.decode(parts[1], Base64.NO_WRAP))
        }
        p.edit().remove("trusted").apply()      // approvals from before pairing had no key
    }

    fun setGain(db: Float) {
        gainDb.value = db
        prefs?.edit()?.putFloat("gainDb", db)?.apply()
    }

    fun setAutoLevel(on: Boolean) {
        autoLevel.value = on
        prefs?.edit()?.putBoolean("autoLevel", on)?.apply()
    }

    fun setEnabled(on: Boolean) {
        enabled.value = on
        prefs?.edit()?.putBoolean("enabled", on)?.apply()
    }

    fun setCallMode(on: Boolean) {
        callMode.value = on
        prefs?.edit()?.putBoolean("callMode", on)?.apply()
    }

    fun setMic(key: String) {
        micKey.value = key
        prefs?.edit()?.putString("micKey", key)?.apply()
    }

    fun setProcessing(p: Processing) {
        processing.value = p
        prefs?.edit()?.putString("processing", p.name)?.apply()
    }

    fun paired(pcId: String): Secure.Paired? = pairs[pcId]

    fun addPair(pair: Secure.Paired) {
        pairs[pair.pcId] = pair
        savePairs()
    }

    fun forgetPcs() {
        pairs.clear()
        savePairs()
    }

    private fun savePairs() {
        val set = pairs.values.map { "${it.pcId}|${Base64.encodeToString(it.key, Base64.NO_WRAP)}|${it.name}" }.toSet()
        prefs?.edit()?.putStringSet("pairs", set)?.apply()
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
