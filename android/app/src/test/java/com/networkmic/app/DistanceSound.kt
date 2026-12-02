package com.networkmic.app

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class DistanceSound {
    /** Gain of the shelf at one frequency, measured with a sine wave. */
    private fun gainAt(freq: Double): Double {
        val shelf = HighShelf(48000, 2500f, 6f)
        val n = 48000
        val x = FloatArray(n) { (10000 * sin(2 * PI * freq * it / 48000)).toFloat() }
        shelf.process(x, n)
        val tail = x.copyOfRange(n / 2, n)
        val rms = sqrt(tail.sumOf { it.toDouble() * it } / tail.size)
        return 20 * log10(rms / (10000 / sqrt(2.0)))
    }

    @Test
    fun clarityBoostLiftsOnlyTheHighs() {
        assertEquals(0.0, gainAt(200.0), 0.5)
        assertEquals(6.0, gainAt(10000.0), 0.5)
        assertEquals(3.0, gainAt(2500.0), 1.0)   // half way at the corner
    }

    /** Runs Distance's shaping over NAME.pcm files in NM_PCM_DIR, giving NAME.distance (to compare by ear). */
    @Test
    fun runOnFiles() {
        val dir = System.getenv("NM_PCM_DIR")
        assumeTrue(dir != null)
        for (file in File(dir!!).listFiles()!!.filter { it.extension == "pcm" }) {
            val input = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val out = ByteBuffer.allocate(input.remaining() * 2).order(ByteOrder.LITTLE_ENDIAN)
            val tone = Processing.DISTANCE.tone.map { (hz, db) -> HighShelf(48000, hz, db) }
            val gain = 10f.pow(Processing.DISTANCE.extraDb / 20f)
            val frame = FloatArray(480)
            while (input.remaining() >= 480) {
                for (i in 0 until 480) frame[i] = input.get().toFloat()
                for (t in tone) t.process(frame, 480)
                for (i in 0 until 480) out.putShort((frame[i] * gain).toInt().coerceIn(-32768, 32767).toShort())
            }
            File(dir, file.nameWithoutExtension + ".distance").writeBytes(out.array().copyOf(out.position()))
        }
    }
}
