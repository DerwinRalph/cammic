package com.networkmic.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Records the microphone and streams it to the PC that says hello.
 * The wire protocol is described at the top of pc/network_mic.py.
 */
class MicService : Service() {
    companion object {
        const val PORT = 50555
        const val ACTION_STOP = "com.networkmic.app.STOP"
        const val ACTION_MUTE = "com.networkmic.app.MUTE"
        private const val RATE = 48000
        private const val FRAME = 480                 // 10 ms
        private const val HEADER = 9
        private const val CEILING = 30000f            // limiter keeps peaks under this
        private const val AUTO_TARGET_RMS = 3277f     // auto level aims for about -20 dBFS
        private const val AUTO_GATE_RMS = 60f         // below about -55 dBFS is room noise: leave the gain alone
        private const val AUTO_MAX_GAIN = 31.6f       // +30 dB
        private const val AUTO_MIN_GAIN = 0.1f        // -20 dB
        private const val HELLO_TIMEOUT_MS = 4000L
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL = "stream"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MicService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MicService::class.java))
        }
    }

    private class Target(val id: String, val addr: SocketAddress, @Volatile var lastHello: Long)

    @Volatile private var alive = false
    @Volatile private var target: Target? = null
    private var socket: DatagramSocket? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Mic.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_MUTE -> {
                Mic.muted.value = !Mic.muted.value
                if (!alive) stopSelf()
            }
            else -> if (!alive) begin()
        }
        // Not sticky: Android does not let a microphone service restart itself from the background.
        return START_NOT_STICKY
    }

    private fun begin() {
        val sock = try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW)
            )
            startForeground(NOTIFICATION_ID, notification(null, Mic.muted.value, false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
        } catch (e: Exception) {
            Mic.error.value = "Could not start: ${e.message}"
            stopSelf()
            return
        }
        socket = sock
        alive = true
        Mic.error.value = null
        Mic.running.value = true

        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "networkmic:stream").apply { acquire() }
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "networkmic:stream").apply { acquire() }

        thread(name = "nm-net") { netLoop(sock) }
        thread(name = "nm-audio") { audioLoop(sock) }
        scope.launch {
            combine(Mic.connectedPc, Mic.muted, Mic.pending) { pc, muted, pending ->
                notification(pc, muted, pending != null)
            }.collect { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, it) }
        }
    }

    override fun onDestroy() {
        alive = false
        socket?.close()
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        Mic.running.value = false
        Mic.connectedPc.value = null
        Mic.pending.value = null
        Mic.level.value = 0f
        super.onDestroy()
    }

    private fun notification(pc: String?, muted: Boolean, pending: Boolean): Notification {
        fun service(action: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, MicService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val text = when {
            pending -> "A PC wants to connect — tap to review"
            pc == null -> "Waiting for the PC"
            muted -> "Muted — connected to $pc"
            else -> "Live — streaming to $pc"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
            .setContentTitle("Network Mic")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, if (muted) "Unmute" else "Mute", service(ACTION_MUTE, 1)).build())
            .addAction(Notification.Action.Builder(null, "Stop", service(ACTION_STOP, 2)).build())
            .build()
    }

    // ---------- network: discovery and hellos from the PC ----------

    private fun netLoop(sock: DatagramSocket) {
        val buf = ByteArray(512)
        val packet = DatagramPacket(buf, buf.size)
        while (alive) {
            try {
                packet.setData(buf, 0, buf.size)
                sock.receive(packet)
            } catch (e: IOException) {
                if (!alive) break
                continue
            }
            val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
            if (!text.startsWith("NMIC1 ")) continue
            val parts = text.split(' ', limit = 4)
            val from = packet.socketAddress
            when (parts.getOrNull(1)) {
                "FIND" -> reply(sock, from, "HERE ${Build.MODEL}")
                "HELLO" -> {
                    val id = parts.getOrNull(2) ?: continue
                    val name = parts.getOrNull(3) ?: "PC"
                    reply(sock, from, hello(id, name, from, packet.address.hostAddress ?: "?"))
                }
                "BYE" -> if (target?.id == parts.getOrNull(2)) drop()
            }
        }
    }

    private fun hello(id: String, name: String, from: SocketAddress, ip: String): String {
        if (Mic.isDenied(id)) return "DENIED"
        if (!Mic.isTrusted(id)) {
            if (Mic.pending.value == null) Mic.pending.value = PcInfo(id, name, ip)
            return "PENDING"
        }
        val current = target
        if (current != null && current.id != id) return "BUSY"
        target = Target(id, from, SystemClock.elapsedRealtime())
        Mic.connectedPc.value = name
        return "OK ${Build.MODEL}"
    }

    private fun reply(sock: DatagramSocket, to: SocketAddress, message: String) {
        val bytes = "NMIC1 $message".toByteArray()
        try {
            sock.send(DatagramPacket(bytes, bytes.size, to))
        } catch (_: IOException) {
        }
    }

    private fun drop() {
        target = null
        Mic.connectedPc.value = null
    }

    // ---------- audio: record, apply gain, send ----------

    @SuppressLint("MissingPermission") // the activity only starts the service once RECORD_AUDIO is granted
    private fun openRecord(processing: Processing): AudioRecord? = try {
        val format = AudioFormat.Builder()
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val minBytes = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord.Builder()
            .setAudioSource(processing.source)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBytes, FRAME * 2 * 4))
            .build()
        record.startRecording()
        if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record else {
            record.release()
            null
        }
    } catch (e: Exception) {
        null
    }

    private fun audioLoop(sock: DatagramSocket) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val audioManager = getSystemService(AudioManager::class.java)
        val frame = ShortArray(FRAME)
        val out = ByteArray(HEADER + FRAME * 2)
        "NMA1".toByteArray().copyInto(out)
        var record: AudioRecord? = null
        var mode: Processing? = null
        var micKey: String? = null
        var seq = 0
        var limiter = 1f      // extra gain reduction currently applied, 0..1
        var autoGain = 1f     // gain chosen by auto level
        var level = 0f

        try {
            while (alive) {
                val wantMode = Mic.processing.value
                if (record == null || mode != wantMode) {
                    record?.release()
                    // Call mode is what makes One UI offer its Mic mode tile.
                    audioManager.mode = if (wantMode == Processing.VOICE)
                        AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
                    record = openRecord(wantMode)
                    mode = wantMode
                    micKey = null
                    if (record == null) {
                        Mic.error.value = "Could not open the microphone. Is another app using it?"
                        Thread.sleep(500)
                        continue
                    }
                    Mic.error.value = null
                }
                val wantMic = Mic.micKey.value
                if (micKey != wantMic) {
                    record.preferredDevice = Mic.findDevice(this, wantMic)
                    micKey = wantMic
                }

                val n = record.read(frame, 0, FRAME)
                if (n <= 0) {
                    record.release()
                    record = null
                    Thread.sleep(200)
                    continue
                }

                // Sensitivity, with a limiter so boosting does not turn loud sounds into crackle:
                // the reduction drops at once when a frame would clip and recovers gradually.
                var peak = 0
                var squares = 0.0
                for (i in 0 until n) {
                    val s = frame[i].toInt()
                    peak = maxOf(peak, abs(s))
                    squares += s.toDouble() * s
                }
                val gain = if (Mic.autoLevel.value) {
                    // Auto level: steer the loudness of speech toward the target. It turns down
                    // quickly (about 0.2 s) and up slowly (about 2 s), and holds still during
                    // silence so pauses do not pump up the background noise.
                    val rms = sqrt(squares / n).toFloat()
                    if (rms > AUTO_GATE_RMS) {
                        val wanted = (AUTO_TARGET_RMS / rms).coerceIn(AUTO_MIN_GAIN, AUTO_MAX_GAIN)
                        autoGain += (wanted - autoGain) * (if (wanted < autoGain) 0.05f else 0.005f)
                    }
                    autoGain
                } else {
                    10f.pow(Mic.gainDb.value / 20f)
                }
                val needed = if (peak * gain > CEILING) CEILING / (peak * gain) else 1f
                val next = min(needed, min(1f, limiter * 1.06f))
                val step = (next - limiter) / n
                var g = limiter
                var outPeak = 0
                for (i in 0 until n) {
                    g += step
                    val v = (frame[i] * gain * g).toInt().coerceIn(-32768, 32767)
                    out[HEADER + 2 * i] = v.toByte()
                    out[HEADER + 2 * i + 1] = (v shr 8).toByte()
                    outPeak = maxOf(outPeak, abs(v))
                }
                limiter = next

                val muted = Mic.muted.value
                level = maxOf(outPeak / 32768f, level * 0.8f)
                Mic.level.value = if (muted) 0f else level

                val t = target ?: continue
                if (SystemClock.elapsedRealtime() - t.lastHello > HELLO_TIMEOUT_MS) {
                    if (target === t) drop()
                    continue
                }
                seq++
                out[4] = (seq ushr 24).toByte()
                out[5] = (seq ushr 16).toByte()
                out[6] = (seq ushr 8).toByte()
                out[7] = seq.toByte()
                out[8] = if (muted) 1 else 0
                // While muted nothing recorded leaves the phone; a short keep-alive tells the PC why.
                if (muted && seq % 10 != 0) continue
                val length = if (muted) HEADER else HEADER + n * 2
                try {
                    sock.send(DatagramPacket(out, length, t.addr))
                } catch (_: IOException) {
                }
            }
        } finally {
            record?.release()
            audioManager.mode = AudioManager.MODE_NORMAL
        }
    }
}
