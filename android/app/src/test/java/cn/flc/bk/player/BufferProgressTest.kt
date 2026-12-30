package cn.flc.bk.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class BufferProgressTest {
    @Test fun eachNewHighWaterMarkGetsAFullWindowWithoutPolling() = runBlocking {
        val positions = longArrayOf(800L, 801L, 1_500L, 1_500L)
        val times = mutableListOf<Long>()
        withTimeout(2_000L) {
            awaitBufferTimeout(25L) {
                times.add(System.nanoTime())
                positions[times.lastIndex]
            }
        }
        assertEquals(positions.size, times.size)
        for ((start, end) in times.zipWithNext()) {
            assertTrue("Sampled before the 25ms window elapsed", end - start >= 25_000_000L)
        }
    }

    @Test fun stationaryBackwardsAndUnknownClocksCannotExtendTheWait() = runBlocking {
        for ((initial, next) in listOf(20L to 20L, 20L to 10L, 20L to -1L, Long.MIN_VALUE to 0L)) {
            var samples = 0
            withTimeout(2_000L) {
                awaitBufferTimeout(10L) { if (++samples == 1) initial else next }
            }
            assertEquals(2, samples)
        }
    }

    @Test fun pausingCancelsTheOriginalOrRenewedDeadlineWithoutReportingATimeout() = runBlocking {
        for (renewed in listOf(false, true)) {
            val advanced = CompletableDeferred<Unit>()
            var samples = 0
            var expired = false
            val wait = launch(start = CoroutineStart.UNDISPATCHED) {
                val read = {
                    if (++samples == 2) advanced.complete(Unit)
                    samples.toLong()
                }
                if (renewed) awaitBufferTimeout(25L, read) else awaitBufferTimeout(bufferedPosition = read)
                expired = true
            }
            assertEquals(1, samples)
            if (renewed) withTimeout(2_000L) { advanced.await() }
            wait.cancelAndJoin()
            assertTrue(wait.isCancelled)
            assertFalse(expired)
            assertEquals(if (renewed) 2 else 1, samples)
        }
    }
}
