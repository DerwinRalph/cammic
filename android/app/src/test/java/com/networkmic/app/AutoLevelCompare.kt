package com.networkmic.app

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs the phone's whole sound chain (Distance tone, Auto level, the +2.5 dB boost, the limiter)
 * over NM_PCM_DIR/level.pcm: "old" is the earlier Auto level tuning with the earlier limiter,
 * "new" is what the phone does now.
 */
class AutoLevelCompare {
    @Test
    fun run() {
        val dir = System.getenv("NM_PCM_DIR")
        assumeTrue(dir != null)
        val file = File(dir!!, "level.pcm")
        assumeTrue(file.exists())
        for ((name, auto) in listOf(
            "old" to AutoLevel(steadyInPauses = false),
            "new" to AutoLevel(),
            "strict" to AutoLevel(trackRange = 15f, target = -20f),
        )) {
            val tone = Processing.CLEAN.tone.map { (hz, db) -> HighShelf(48000, hz, db) }
            val limiter = Limiter()
            val trace = StringBuilder()
            auto.trace = { trace.append(it).append('\n') }
            var oldLimit = 1f
            val input = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val out = ByteBuffer.allocate(input.remaining() * 2).order(ByteOrder.LITTLE_ENDIAN)
            val gainLog = StringBuilder()
            val frame = FloatArray(480)
            val gains = FloatArray(480)
            while (input.remaining() >= 480) {
                for (i in 0 until 480) frame[i] = input.get().toFloat()
                for (t in tone) t.process(frame, 480)
                auto.process(frame, 480, gains)
                gainLog.append(gains[479]).append('\n')
                for (i in 0 until 480) frame[i] *= gains[i] * 1.33f
                if (true) limiter.process(frame, 480) else {
                    // the earlier limiter: eases down across the frame, so a sudden peak can clip
                    var peak = 0f
                    for (i in 0 until 480) peak = maxOf(peak, kotlin.math.abs(frame[i]))
                    val next = minOf(if (peak > 30000f) 30000f / peak else 1f, minOf(1f, oldLimit * 1.06f))
                    val step = (next - oldLimit) / 480
                    var g = oldLimit
                    for (i in 0 until 480) { g += step; frame[i] *= g }
                    oldLimit = next
                }
                for (i in 0 until 480) out.putShort(frame[i].toInt().coerceIn(-32768, 32767).toShort())
            }
            File(dir, "level.$name").writeBytes(out.array().copyOf(out.position()))
            File(dir, "level.$name.gains").writeText(gainLog.toString())
            File(dir, "level.$name.trace").writeText(trace.toString())
        }
    }
}
