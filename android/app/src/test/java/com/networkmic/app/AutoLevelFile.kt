package com.networkmic.app

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs AutoLevel over raw 48 kHz mono PCM16 files: every NAME.pcm in NM_PCM_DIR gives NAME.out. */
class AutoLevelFile {
    @Test
    fun run() {
        val dir = System.getenv("NM_PCM_DIR")
        assumeTrue(dir != null)
        for (file in File(dir!!).listFiles()!!.filter { it.extension == "pcm" }) {
            val input = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val out = ByteBuffer.allocate(input.remaining() * 2).order(ByteOrder.LITTLE_ENDIAN)
            val auto = AutoLevel()
            val frame = FloatArray(480)
            val gains = FloatArray(480)
            while (input.remaining() >= 480) {
                for (i in 0 until 480) frame[i] = input.get().toFloat()
                auto.process(frame, 480, gains)
                for (i in 0 until 480) out.putShort((frame[i] * gains[i]).toInt().coerceIn(-32768, 32767).toShort())
            }
            File(dir, file.nameWithoutExtension + ".out").writeBytes(out.array().copyOf(out.position()))
        }
    }
}
