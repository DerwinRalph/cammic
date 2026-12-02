package com.networkmic.app

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs Auto level with its current and a faster tuning over NM_PCM_DIR/level.pcm, for listening. */
class AutoLevelCompare {
    @Test
    fun run() {
        val dir = System.getenv("NM_PCM_DIR")
        assumeTrue(dir != null)
        val file = File(dir!!, "level.pcm")
        assumeTrue(file.exists())
        for ((name, auto) in listOf(
            "old" to AutoLevel(),
            "new" to AutoLevel(settle = 0.012f, rise = 15f),
        )) {
            val input = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val out = ByteBuffer.allocate(input.remaining() * 2).order(ByteOrder.LITTLE_ENDIAN)
            val gainLog = StringBuilder()
            val frame = FloatArray(480)
            val gains = FloatArray(480)
            while (input.remaining() >= 480) {
                for (i in 0 until 480) frame[i] = input.get().toFloat()
                auto.process(frame, 480, gains)
                gainLog.append(gains[479]).append('\n')
                for (i in 0 until 480) out.putShort((frame[i] * gains[i]).toInt().coerceIn(-32768, 32767).toShort())
            }
            File(dir, "level.$name").writeBytes(out.array().copyOf(out.position()))
            File(dir, "level.$name.gains").writeText(gainLog.toString())
        }
    }
}
