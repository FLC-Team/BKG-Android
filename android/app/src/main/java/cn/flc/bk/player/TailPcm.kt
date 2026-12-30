package cn.flc.bk.player

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** Analyse the same 50 ms blocks as the desktop, aligned backwards from the decoded
 * end. Keep a ring for the final 10% (at most 15 s) and one boundary block only.
 * No PCM is attached to the queue, persisted, or mixed into the audible deck.
 */
internal class TailPcm(val sampleRate: Int, val channels: Int, val mediaDurationMs: Long) {
    private companion object {
        const val MAX_SAMPLES = 128L * 1024 * 1024 / 4
        val peak = 10.0.pow(-55.0 / 20)
        val energy = 10.0.pow(-65.0 / 10)
    }

    private var valid = sampleRate in 8_000..96_000 && channels in 1..8 &&
        mediaDurationMs in 1..600_000L &&
        (mediaDurationMs * sampleRate + 999) / 1_000 * channels <= MAX_SAMPLES
    private val block = (sampleRate * .05).roundToInt()
    // Up to 100 ms of metadata uncertainty shifts the 10% boundary by 10 ms.
    private val capacity = if (valid) minOf(15L * sampleRate,
        ((mediaDurationMs + 100L) * sampleRate + 9_999) / 10_000).toInt() + block + 1 else 0
    private val pcm = FloatArray(capacity * channels)
    private var frames = 0
    private var write = 0

    /** A partial frame, invalid sample or unbounded stream invalidates the whole result. */
    fun append(data: ByteBuffer, floatingPoint: Boolean): Boolean {
        if (!valid) return false
        val stride = channels * if (floatingPoint) 4 else 2
        val incoming = data.remaining() / stride
        if (data.remaining() % stride != 0 || (frames.toLong() + incoming) * channels > MAX_SAMPLES) {
            valid = false
            return false
        }
        data.order(ByteOrder.LITTLE_ENDIAN)
        while (data.hasRemaining()) {
            val sample = if (floatingPoint) data.float else data.short / 32768f
            if (!sample.isFinite()) {
                valid = false
                return false
            }
            pcm[write++] = sample
            if (write == pcm.size) write = 0
        }
        frames += incoming
        return true
    }

    /** The extractor may start near the end. Require the entire guard and scan window
     * and an observed EOS matching the confirmed decoder, never just a silent prefix.
     */
    fun finish(decodedEndUs: Long): Long? {
        if (!valid || decodedEndUs !in 1..600_000_000L ||
            abs(decodedEndUs - mediaDurationMs * 1_000) > 100_000L) return null
        val length = ((decodedEndUs * sampleRate + 500_000) / 1_000_000).toInt()
        if (length.toLong() * channels > MAX_SAMPLES || frames > length) return null
        val window = maxOf(length - sampleRate * 15, (length * 9 + 9) / 10)
        val guard = (window - block).coerceAtLeast(0)
        val origin = length - frames
        if (origin > guard || length - guard > capacity) return null
        var end = length
        while (end > guard) {
            val start = maxOf(guard, end - block)
            if (!quiet(start - origin, end - origin)) {
                val silence = maxOf(window, end)
                if ((length - silence) * 2 < sampleRate * 3) return null
                return (silence * 1_000L + sampleRate - 1) / sampleRate + 250L
            }
            end = start
        }
        // The entire region was quiet. There is no positive sound-to-silence boundary.
        return null
    }

    /** Never average across speakers: a quiet channel must not mask a later sound. */
    private fun quiet(start: Int, end: Int): Boolean {
        for (channel in 0 until channels) {
            var sum = 0.0
            var index = (start % capacity) * channels + channel
            for (frame in start until end) {
                val value = pcm[index].toDouble()
                if (abs(value) > peak) return false
                sum += value * value
                index += channels
                if (index >= pcm.size) index = channel
            }
            if (sum > (end - start) * energy) return false
        }
        return true
    }
}
