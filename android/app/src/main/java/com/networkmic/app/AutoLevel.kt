package com.networkmic.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Keeps peaks under [ceiling]. It turns down at once, for the whole 10 ms frame, when a frame
 * would go over (a gradual turn-down lets the start of a sudden loud word clip), and comes back
 * up over about a fifth of a second.
 */
class Limiter(private val ceiling: Float = 30000f) {
    private var gain = 1f

    fun process(x: FloatArray, n: Int) {
        var peak = 0f
        for (i in 0 until n) peak = max(peak, abs(x[i]))
        val needed = if (peak > ceiling) ceiling / peak else 1f
        val next = min(needed, min(1f, gain * 1.06f))
        if (next < gain) {
            for (i in 0 until n) x[i] *= next
        } else {
            val step = (next - gain) / n
            var g = gain
            for (i in 0 until n) {
                g += step
                x[i] *= g
            }
        }
        gain = next
    }
}

/** A high shelf (RBJ, slope 1): lifts everything above [freq] by [db]. Works in place. */
class HighShelf(rate: Int, freq: Float, db: Float) {
    private val b0: Float
    private val b1: Float
    private val b2: Float
    private val a1: Float
    private val a2: Float
    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f

    init {
        val a = 10.0.pow(db / 40.0)
        val w = 2 * PI * freq / rate
        val c = cos(w)
        val al = sin(w) / 2 * sqrt(2.0)
        val sa = sqrt(a)
        val a0 = (a + 1) - (a - 1) * c + 2 * sa * al
        b0 = (a * ((a + 1) + (a - 1) * c + 2 * sa * al) / a0).toFloat()
        b1 = (-2 * a * ((a - 1) + (a + 1) * c) / a0).toFloat()
        b2 = (a * ((a + 1) + (a - 1) * c - 2 * sa * al) / a0).toFloat()
        a1 = (2 * ((a - 1) - (a + 1) * c) / a0).toFloat()
        a2 = (((a + 1) - (a - 1) * c - 2 * sa * al) / a0).toFloat()
    }

    fun process(x: FloatArray, n: Int) {
        for (i in 0 until n) {
            val v = x[i]
            val y = b0 * v + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = v
            y2 = y1
            y1 = y
            x[i] = y
        }
    }
}

/**
 * Keeps speech at a steady volume without turning up the room.
 *
 * It follows how loud the *speaker* is over seconds, not each syllable, so it does not pump.
 * It tracks the background noise and never lifts it past [NOISE_CEILING], and it eases the
 * sound down between sentences. A high-pass filter removes desk rumble first.
 * Works on 10 ms frames; levels are in dBFS. Plain JVM code so it can be tested without a phone.
 */
/**
 * [settle] is how fast the level estimate follows a quieter voice (per 10 ms frame), and [rise]
 * how fast the gain may climb, in dB per second.
 */
class AutoLevel(
    private val rate: Int = 48000,
    private val settle: Float = 0.012f,
    private val rise: Float = 15f,
) {
    private companion object {
        const val TARGET = -24f           // RMS of speech, leaving room for a sudden loud word
        const val MAX_GAIN = 30f
        const val MIN_GAIN = -20f
        const val NOISE_CEILING = -46f    // background after gain
        const val SPEECH_MARGIN = 8f      // this far above the background counts as speech
        const val QUIETEST_SPEECH = -62f
        const val DUCK = -12f             // between sentences
        const val HOLD_FRAMES = 35        // 350 ms after the last speech, so word ends survive
    }

    private var noise = -70f
    private var speech = TARGET
    private var heard = false
    private var gain = 0f                 // dB, slow
    private var duck = 0f                 // dB, quick
    private var hold = 0
    private var last = 1f                 // linear, at the end of the previous frame

    // High-pass at 85 Hz (second order Butterworth)
    private val b0: Float
    private val b1: Float
    private val a1: Float
    private val a2: Float
    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f

    init {
        val w = 2 * PI * 85 / rate
        val alpha = sin(w) / sqrt(2.0)
        val a0 = 1 + alpha
        b0 = ((1 + cos(w)) / 2 / a0).toFloat()
        b1 = (-(1 + cos(w)) / a0).toFloat()
        a1 = (-2 * cos(w) / a0).toFloat()
        a2 = ((1 - alpha) / a0).toFloat()
    }

    /** Filters [frame] in place and fills [gains] with the gain for each sample. */
    fun process(frame: FloatArray, n: Int, gains: FloatArray) {
        var squares = 0.0
        for (i in 0 until n) {
            val x = frame[i]
            val y = b0 * (x + x2) + b1 * x1 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            frame[i] = y
            squares += y.toDouble() * y
        }
        val seconds = n.toFloat() / rate
        val level = (10 * log10(max(squares / n, 1e-3) / (32768.0 * 32768.0))).toFloat()

        // Background: falls quickly to any quieter moment and rises slowly, so speech barely moves it.
        noise = if (level < noise) noise + (level - noise) * 0.2f else noise + min(level - noise, 3f * seconds)
        val talking = level > noise + SPEECH_MARGIN && level > QUIETEST_SPEECH
        if (talking) {
            hold = HOLD_FRAMES
            if (!heard) {
                heard = true
                speech = level
            }
            // Loud syllables carry the level; the quiet ends of words pull it down only slowly.
            speech += (level - speech) * (if (level > speech) 0.03f else settle)
        } else if (hold > 0) hold--

        if (heard) {
            val wanted = min(TARGET - speech, NOISE_CEILING - noise).coerceIn(MIN_GAIN, MAX_GAIN)
            gain += (wanted - gain).coerceIn(-20f * seconds, rise * seconds)
        }
        // Open within a frame or two so word beginnings are kept; close over about half a second.
        duck = if (hold > 0 || !heard) min(0f, duck + 12f) else max(DUCK, duck - 25f * seconds)

        val next = 10f.pow((gain + duck) / 20f)
        val step = (next - last) / n
        for (i in 0 until n) gains[i] = last + step * (i + 1)
        last = next
    }
}
