package com.networkmic.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.content.pm.PackageManager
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/**
 * Records the microphone and streams it to the PC that says hello.
 * The wire protocol is described in desktop/src/receiver.rs and desktop/src/secure.rs.
 */
class MicService : Service() {
    companion object {
        const val PORT = 50555
        const val ACTION_STOP = "com.networkmic.app.STOP"
        const val ACTION_MUTE = "com.networkmic.app.MUTE"
        private const val RATE = 48000
        private const val FRAME = 480                 // 10 ms
        private const val HANDSHAKE_MS = 5000
        private const val PAIR_SECONDS = 60L
        private const val MAX_CONNECTIONS = 4
        private const val CEILING = 30000f            // limiter keeps peaks under this
        private const val BOOST = 1.33f               // +2.5 dB on top of every setting: phones record quietly
        private const val STATS_MS = 2000L
        private const val PING_TIMEOUT_MS = 4000L
        private const val SEND_BUFFER = 256 * 1024    // small, so congestion shows up here and not as delay
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL = "stream"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MicService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MicService::class.java))
        }
    }

    /** One connected PC. Audio starts once its first genuine UDP ping shows where to send it. */
    private class Target(val id: String, val session: Secure.Session, val socket: Socket) {
        @Volatile var addr: SocketAddress? = null
        @Volatile var lastPing = SystemClock.elapsedRealtime()
        var seq = 0             // audio thread only; never reused within a session
        lateinit var sender: PcSender
    }

    @Volatile private var alive = false
    @Volatile private var target: Target? = null
    private var socket: DatagramSocket? = null
    private var server: ServerSocket? = null
    private var camera: CameraEngine? = null
    private val connections = AtomicInteger()
    private val open: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Mic.init(this)
        Cam.init(this)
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
            startForeground(NOTIFICATION_ID, notification(null, Mic.muted.value, false), foregroundTypes())
            server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
        } catch (e: Exception) {
            server?.close()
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
        thread(name = "nm-accept") { acceptLoop(server!!) }
        thread(name = "nm-audio") { audioLoop(sock) }
        thread(name = "nm-watch") { watchLoop() }
        val engine = CameraEngine(this, { packet, key -> target?.sender?.video(packet, key) }, ::sendInfo)
        camera = engine
        // Which hardware may be used in the background follows from what is switched on.
        scope.launch {
            combine(Mic.enabled, Cam.enabled) { mic, cam -> mic to cam }.drop(1).collect {
                try {
                    startForeground(NOTIFICATION_ID,
                        notification(Mic.connectedPc.value, Mic.muted.value, Mic.pending.value != null), foregroundTypes())
                } catch (e: Exception) {
                    Cam.enabled.value = false
                    Cam.error.value = "Open CamMic to switch the camera on"
                }
                engine.update()
                sendInfo()
            }
        }
        for (change in listOf(Cam.mode, Cam.zoom, Cam.bitrate, Cam.torch, Cam.focusLock, Cam.exposureLock,
            Cam.focusPoint, Cam.previewVisible, Cam.rotate, Cam.hot, Cam.lowLight,
            Manual.on, Manual.iso, Manual.shutter, Manual.ev, Manual.whiteBalance, Manual.focus)) scope.launch { change.drop(1).collect { engine.update() } }
        for (change in listOf(Cam.mirror, Cam.hot, Cam.live)) scope.launch { change.drop(1).collect { sendInfo() } }
        if (Cam.enabled.value) engine.update()
        val watched = listOf(Mic.enabled, Mic.muted, Mic.processing, Mic.autoLevel, Mic.gainDb, Mic.micKey, Mic.callMode,
            Cam.enabled, Cam.error, Cam.mode, Cam.zoom, Cam.bitrate, Cam.torch, Cam.focusLock, Cam.exposureLock,
            Cam.mirror, Cam.rotate, Cam.lowLight, Cam.lenses,
            Manual.on, Manual.iso, Manual.shutter, Manual.ev, Manual.whiteBalance, Manual.focus)
        for (flow in watched) scope.launch { flow.drop(1).collect { settingsChanged() } }
        // Auto level's gain moves all the time: a small message of its own, not the whole settings
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(200)
                val t = target ?: continue
                if (!Mic.autoLevel.value) continue
                try {
                    t.sender.control(JSONObject().put("t", "gain").put("db", Mic.autoGain.value.toDouble()).toString())
                } catch (_: Exception) {
                }
            }
        }
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(STATS_MS)
                if (target != null) sendStats()
            }
        }
        scope.launch {
            combine(Mic.connectedPc, Mic.muted, Mic.pending, Cam.enabled) { pc, muted, pending, _ ->
                notification(pc, muted, pending != null)
            }.collect { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, it) }
        }
    }

    override fun onDestroy() {
        alive = false
        camera?.close()
        camera = null
        socket?.close()
        server?.close()
        Mic.pending.value?.answer(false)
        open.forEach { closeQuietly(it) }
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        Mic.running.value = false
        Mic.connectedPc.value = null
        Mic.pending.value = null
        Mic.level.value = 0f
        super.onDestroy()
    }

    private fun has(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun foregroundTypes(): Int {
        var types = 0
        if (has(Manifest.permission.RECORD_AUDIO)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (has(Manifest.permission.CAMERA) && Cam.enabled.value) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        return types
    }

    private fun notification(pc: String?, muted: Boolean, pending: Boolean): Notification {
        fun service(action: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, MicService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val text = when {
            pending -> "A PC wants to pair — tap to review"
            pc == null -> "Waiting for the PC"
            muted && Cam.enabled.value -> "Camera on, muted — connected to $pc"
            muted -> "Muted — connected to $pc"
            Cam.enabled.value -> "Camera on — streaming to $pc"
            else -> "Live — streaming to $pc"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
            .setContentTitle("CamMic")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, if (muted) "Unmute" else "Mute", service(ACTION_MUTE, 1)).build())
            .addAction(Notification.Action.Builder(null, "Stop", service(ACTION_STOP, 2)).build())
            .build()
    }

    // ---------- network: discovery and pings over UDP ----------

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
            val t = target
            if (t != null && t.session.isPing(buf, packet.length)) {
                t.addr = packet.socketAddress
                t.lastPing = SystemClock.elapsedRealtime()
            } else if (String(buf, 0, packet.length, Charsets.ISO_8859_1) == "NMIC2 FIND") {
                val bytes = "NMIC2 HERE ${Mic.phoneId} ${Build.MODEL}".toByteArray()
                try {
                    sock.send(DatagramPacket(bytes, bytes.size, packet.socketAddress))
                } catch (_: IOException) {
                }
            }
        }
    }

    // ---------- network: pairing and sessions over TCP ----------

    private fun acceptLoop(server: ServerSocket) {
        while (alive) {
            val s = try {
                server.accept()
            } catch (e: IOException) {
                if (!alive) break
                continue
            }
            if (connections.get() >= MAX_CONNECTIONS) {
                closeQuietly(s)
                continue
            }
            connections.incrementAndGet()
            open += s
            thread(name = "nm-pc") {
                try {
                    s.soTimeout = HANDSHAKE_MS
                    s.tcpNoDelay = true
                    s.sendBufferSize = SEND_BUFFER
                    handle(s)
                } catch (_: Exception) {  // closed, refused or malformed: one bad peer must not stop the service
                } finally {
                    closeQuietly(s)
                    open -= s
                    connections.decrementAndGet()
                }
            }
        }
    }

    private fun handle(s: Socket) {
        val input = s.getInputStream()
        val out = s.getOutputStream()
        val first = Secure.read(input)
        when (first.kind) {
            Secure.PAIR -> {
                val pair = Secure.pair(first, input, out, Mic.phoneId, Build.MODEL) { code, name ->
                    val request = PairRequest(name.take(40), s.inetAddress.hostAddress ?: "?", code)
                    if (!alive || !Mic.pending.compareAndSet(null, request)) return@pair false
                    try {
                        request.await(PAIR_SECONDS)
                    } finally {
                        Mic.pending.value = null
                        s.soTimeout = (PAIR_SECONDS * 1000).toInt()   // the PC's user may be slower
                    }
                }
                Mic.addPair(pair)
            }
            Secure.HELLO -> {
                val pair = first.fields.firstOrNull()?.let { Mic.paired(String(it)) }
                val current = target
                if (pair == null) Secure.deny(out, "unpaired")
                else if (current != null && current.id != pair.pcId) Secure.deny(out, "busy")
                else serve(s, pair, Secure.accept(first, input, out, pair.key))
            }
        }
    }

    private fun serve(s: Socket, pair: Secure.Paired, session: Secure.Session) {
        val mine = Target(pair.pcId, session, s)
        mine.sender = PcSender(session, s, { camera?.congested() }, { camera?.requestKeyFrame() })
        target?.let { closeQuietly(it.socket) }  // the same PC reconnected
        target = mine
        Mic.connectedPc.value = pair.name
        s.soTimeout = 0                          // a dead PC is noticed by its missing pings
        sendInfo()
        scope.launch { sendSettings() }
        camera?.setWanted(true)
        try {
            while (alive) control(mine, session.recv())
        } finally {
            mine.sender.close()
            if (target === mine) drop()
        }
    }

    private var settingsJob: kotlinx.coroutines.Job? = null

    /** Settings go to the PC shortly after they stop changing (a zoom slide is many changes). */
    private fun settingsChanged() {
        settingsJob?.cancel()
        settingsJob = scope.launch {
            kotlinx.coroutines.delay(120)
            sendSettings()
        }
    }

    private fun sendSettings() {
        val t = target ?: return
        try {
            t.sender.control(Remote.settings(this).toString())
        } catch (_: Exception) {
        }
    }

    /** A message from the PC: a type byte (0 = JSON; nothing else is defined) and its content. */
    private fun control(from: Target, data: ByteArray) {
        if (data.isEmpty() || data[0].toInt() != 0) return
        val message = JSONObject(String(data, 1, data.size - 1))
        when (message.optString("t")) {
            // Lets the PC work out the offset between the two clocks, and so the video delay.
            "ping" -> from.sender.control(JSONObject().put("t", "pong").put("c", message.optLong("c"))
                .put("p", System.nanoTime() / 1000).toString())
            "key" -> camera?.requestKeyFrame()
            // a setting changed on the PC; applied on the main thread like a tap on the phone
            "set" -> {
                val key = message.optString("k")
                val value = message.opt("v")
                scope.launch { Remote.apply(this@MicService, key, value) }
            }
        }
    }

    /** Tells the PC what it is getting and how to show it. */
    private fun sendInfo() {
        val engine = camera ?: return
        val mode = Cam.mode.value
        target?.sender?.control(JSONObject().put("t", "info")
            .put("mic", Mic.enabled.value && has(Manifest.permission.RECORD_AUDIO))
            .put("cam", Cam.enabled.value).put("live", Cam.live.value)
            .put("rot", engine.rotation).put("mirror", Cam.mirror.value)
            .put("w", mode.width).put("h", mode.height).put("fps", mode.fps)
            .put("codec", if (mode.hevc) "hevc" else "h264").put("hot", Cam.hot.value).toString())
    }

    /** How the phone is doing, for the PC to show. */
    @Suppress("DEPRECATION")  // WifiManager.connectionInfo still reports signal and speed without location access
    private fun sendStats() {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val wifi = try {
            getSystemService(WifiManager::class.java).connectionInfo
        } catch (e: Exception) {
            null
        }
        val stats = JSONObject().put("t", "stats")
            .put("battery", if (level >= 0) level * 100 / scale else JSONObject.NULL)
            .put("charging", plugged).put("temp", temp)
            .put("thermal", getSystemService(PowerManager::class.java).currentThermalStatus)
            .put("rssi", wifi?.rssi?.takeIf { it > -127 } ?: JSONObject.NULL)
            .put("link", wifi?.linkSpeed?.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("band", wifi?.frequency?.let { if (it > 5900) "6 GHz" else if (it > 4900) "5 GHz" else "2.4 GHz" } ?: JSONObject.NULL)
            .put("fps", Cam.measuredFps.toDouble()).put("mbps", Cam.measuredMbps.toDouble())
            .put("lens", Cam.lenses.value.lastOrNull { it.front == Cam.mode.value.front && Cam.zoom.value >= it.zoom - 0.01f }?.label ?: "")
            .put("zoom", Cam.zoom.value.toDouble())
            .put("lowLight", Cam.lowLight.value)
            .put("iso", Manual.liveIso).put("shutter", Manual.liveShutter).put("focus", Manual.liveFocus.toDouble())
            .put("processing", Mic.processing.value.label)
        target?.sender?.control(stats.toString())
    }

    private fun watchLoop() {
        while (alive) {
            Thread.sleep(500)
            val t = target ?: continue
            if (SystemClock.elapsedRealtime() - t.lastPing > PING_TIMEOUT_MS) {
                closeQuietly(t.socket)
                if (target === t) drop()
            }
        }
    }

    private fun closeQuietly(s: Socket) {
        try {
            s.close()
        } catch (_: IOException) {
        }
    }

    private fun drop() {
        target = null
        Mic.connectedPc.value = null
        camera?.setWanted(false)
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
        val pcm = ByteArray(FRAME * 2)
        val packet = ByteArray(FRAME * 2 + 64)
        var record: AudioRecord? = null
        var mode: Processing? = null
        var inCall = false
        var micKey: String? = null
        val limiter = Limiter(CEILING)
        var auto: AutoLevel? = null
        var tone: List<HighShelf> = emptyList()
        var gainFrames = 0
        val samples = FloatArray(FRAME)
        val gains = FloatArray(FRAME)
        var level = 0f

        try {
            while (alive) {
                if (!Mic.enabled.value || !has(Manifest.permission.RECORD_AUDIO)) {
                    record?.release()
                    record = null
                    if (inCall) audioManager.mode = AudioManager.MODE_NORMAL
                    inCall = false
                    Mic.level.value = 0f
                    Thread.sleep(100)
                    continue
                }
                val wantMode = Mic.processing.value
                val wantCall = wantMode.callProcessing && Mic.callMode.value
                if (record == null || mode != wantMode || inCall != wantCall) {
                    record?.release()
                    // Call mode affects the whole phone: it turns other apps' media right down, so
                    // it is only used when asked for (One UI may need it to offer its Mic mode tile).
                    if (inCall != wantCall) audioManager.mode =
                        if (wantCall) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
                    inCall = wantCall
                    record = openRecord(wantMode)
                    mode = wantMode
                    micKey = null
                    auto = null       // a different mic setup has a different level
                    tone = wantMode.tone.map { (hz, db) -> HighShelf(RATE, hz, db) }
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
                for (i in 0 until n) samples[i] = frame[i].toFloat()
                for (t in tone) t.process(samples, n)
                if (Mic.autoLevel.value) {
                    val a = auto ?: AutoLevel(RATE).also { auto = it }
                    a.process(samples, n, gains)
                    if (++gainFrames % 10 == 0) Mic.autoGain.value = a.gainDb
                } else {
                    auto = null
                    // Distance is quieter: it gets extra gain on top of the sensitivity
                    gains.fill(10f.pow((Mic.gainDb.value + mode!!.extraDb) / 20f))
                }
                for (i in 0 until n) samples[i] *= gains[i] * BOOST
                limiter.process(samples, n)
                var outPeak = 0
                for (i in 0 until n) {
                    val v = samples[i].toInt().coerceIn(-32768, 32767)
                    pcm[2 * i] = v.toByte()
                    pcm[2 * i + 1] = (v shr 8).toByte()
                    outPeak = maxOf(outPeak, abs(v))
                }

                val muted = Mic.muted.value
                level = maxOf(outPeak / 32768f, level * 0.8f)
                Mic.level.value = if (muted) 0f else level

                val t = target ?: continue
                val addr = t.addr ?: continue
                val seq = ++t.seq
                // While muted nothing recorded leaves the phone; a short keep-alive tells the PC why.
                if (muted && seq % 10 != 0) continue
                val length = t.session.sealAudio(seq, if (muted) 1 else 0, pcm, if (muted) 0 else n * 2, packet)
                try {
                    sock.send(DatagramPacket(packet, length, addr))
                } catch (_: IOException) {
                }
            }
        } finally {
            record?.release()
            if (inCall) audioManager.mode = AudioManager.MODE_NORMAL
        }
    }
}
