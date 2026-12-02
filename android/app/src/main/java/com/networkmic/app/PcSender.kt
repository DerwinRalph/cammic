package com.networkmic.app

import java.io.IOException
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Sends control messages and video to the PC, in order, from its own thread so that a slow
 * network never holds up the camera. When video backs up it is dropped until the next key
 * frame: late video is worse than a short skip.
 */
class PcSender(
    private val session: Secure.Session,
    private val socket: Socket,
    private val onCongested: () -> Unit,
    private val onNeedKeyFrame: () -> Unit,
) {
    private companion object {
        const val SLOW = 4          // frames waiting: ask for a lower bitrate
        const val MAX = 12          // frames waiting: start over from a key frame
    }

    private val lock = Object()
    private val control = ArrayDeque<ByteArray>()
    private val video = ArrayDeque<ByteArray>()
    private var waitingForKey = true
    private var closed = false

    init {
        thread(name = "cm-send") { run() }
    }

    fun control(json: String) {
        synchronized(lock) {
            if (closed || control.size > 100) return
            control.addLast(byteArrayOf(0) + json.toByteArray())
            lock.notify()
        }
    }

    fun video(packet: ByteArray, key: Boolean) {
        var slow = false
        var needKey = false
        synchronized(lock) {
            if (closed) return
            if (waitingForKey && !key) return
            waitingForKey = false
            if (video.size >= MAX) {
                video.clear()
                slow = true
                if (!key) {
                    waitingForKey = true
                    needKey = true
                }
            }
            if (!waitingForKey) {
                video.addLast(packet)
                if (video.size >= SLOW) slow = true
                lock.notify()
            }
        }
        if (slow) onCongested()
        if (needKey) onNeedKeyFrame()
    }

    fun close() {
        synchronized(lock) {
            closed = true
            lock.notify()
        }
    }

    private fun run() {
        try {
            while (true) {
                val next = synchronized(lock) {
                    while (!closed && control.isEmpty() && video.isEmpty()) lock.wait()
                    if (closed) return
                    control.removeFirstOrNull() ?: video.removeFirst()
                }
                session.send(next)
            }
        } catch (_: IOException) {
            try {
                socket.close()      // the reading side notices and ends the session
            } catch (_: IOException) {
            }
        }
    }
}
