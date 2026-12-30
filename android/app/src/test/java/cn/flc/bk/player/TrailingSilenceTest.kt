package cn.flc.bk.player

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class TrailingSilenceTest {
    // A 20 s track at 8 kHz, with a 2.05 s analysis window including the guard.
    private fun detect(
        start: Int = 140_000, endUs: Long = 20_000_000L, sample: (Int, Int) -> Float
    ): Long? {
        val pcm = TailPcm(8_000, 2, 20_000)
        var cursor = start
        while (cursor < 160_000) {
            val count = minOf(317, 160_000 - cursor)
            val block = ByteBuffer.allocate(8 * count + 7).order(ByteOrder.LITTLE_ENDIAN)
            block.position(3)
            repeat(count) {
                for (channel in 0..1) block.putFloat(sample(cursor, channel))
                cursor++
            }
            block.limit(block.position())
            block.position(3)
            if (!pcm.append(block, true)) return null
        }
        return pcm.finish(endUs)
    }

    @Test fun alignFromEosAndRespectTheExactMinimumAndBoundaryGuard() {
        fun marker(at: Int) = detect { i, ch -> if (i == at && ch == 1) .01f else 0f }
        assertEquals(18_750L, marker(147_999))
        assertNull(marker(148_000)) // 1.45 s is too short
        assertEquals(18_250L, marker(143_999)) // the guard alone contains sound
        assertNull(marker(143_599))
        assertNull(detect { _, _ -> 0f })
    }

    @Test fun quietRmsAndPeakAreRequiredOnEveryChannel() {
        fun ending(level: Float, spike: Float = 0f) = detect { i, ch ->
            when {
                ch == 1 && i == 145_000 -> .02f
                i == 159_998 && ch == 0 -> spike
                i >= 159_600 && ch == 1 -> level
                else -> 0f
            }
        }
        assertEquals(18_400L, ending(.0005f, .0017f))
        assertNull(ending(.0006f)) // significant RMS on only the second channel
        assertNull(ending(0f, .0018f))
        assertNull(ending(0f, Float.NaN))
    }

    @Test fun incompleteInputAndInconsistentMetadataOnlyAllowNaturalEnd() {
        assertNull(detect(start = 143_601) { i, _ -> if (i == 145_000) .1f else 0f })
        assertNull(detect(endUs = 20_101_000) { i, _ -> if (i == 145_000) .1f else 0f })
        val partial = TailPcm(8_000, 2, 20_000L)
        assertFalse(partial.append(ByteBuffer.allocate(3), false))
        assertNull(partial.finish(20_000_000))
        assertFalse(TailPcm(96_000, 8, 600_000L).append(ByteBuffer.allocate(16), false))
    }

    @Test fun aUserSeekOrStallAlwaysNeedsAnotherQuarterSecondOfProgress() {
        val clock = TailAdvance()
        val cut = 18_250L
        assertFalse(clock.observe(12_000, 18_300, cut, true))
        assertFalse(clock.observe(18_300, 18_500, cut, true))
        assertFalse(clock.observe(18_500, 18_600, cut, false))
        assertFalse(clock.observe(null, 18_600, cut, true))
        assertFalse(clock.observe(18_600, 18_849, cut, true))
        assertTrue(clock.observe(18_849, 18_850, cut, true))
        clock.claim()
        assertFalse(clock.observe(18_850, 19_200, cut, true))
        clock.reset()
        assertFalse(clock.observe(19_200, 18_100, cut, true))
        assertTrue(clock.observe(18_100, 18_350, cut, true))
        assertEquals(100L, progressDelayMs(false, 96_000L, 87_900L, 88_500L))
        assertEquals(1_000L, progressDelayMs(false, 96_000L, 87_900L))
    }

    @Test fun aLateResultCannotChangeTheNewFileOrAUserVeto() = runBlocking {
        val tail = TrailingSilence()
        val held = CompletableDeferred<Unit>()
        tail.analyze(this, "a", 30_000) {
            withContext(NonCancellable) { held.await() }
            28_000
        }
        yield()
        tail.analyze(this, "b", 30_000) { 27_500 }
        yield()
        held.complete(Unit)
        yield()
        assertEquals(27_500L, tail.skipAt)
        tail.analyze(this, "b", 30_000) { error("do not repeat analysis") }
        tail.analyze(this, "b", 30_500) { 29_000 }
        tail.clear()
        yield()
        assertNull(tail.skipAt)
    }
}
