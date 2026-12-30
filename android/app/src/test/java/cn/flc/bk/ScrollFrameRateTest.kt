package cn.flc.bk

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ScrollFrameRateTest {
    @Test fun preferSupported120AndNeverCapAFasterDisplay() {
        val rates = listOf(165f, 60f, 144f, 119.88f, 90f)
        assertEquals(119.88f, scrollRefreshRate(rates, 60f))
        assertEquals(0f, scrollRefreshRate(rates, 144f))
        assertEquals(90f, scrollRefreshRate(listOf(60f, 90f), 60f))
        assertEquals(144f, scrollRefreshRate(listOf(144f, 60f), 60f))
        assertEquals(0f, scrollRefreshRate(listOf(60.000004f, Float.NaN), 60f))
        assertEquals(0f, scrollRefreshRate(emptyList(), 60f))
    }

    @Test fun transientRowsNeverStartReadsAndThumbWaitsForRelease() = runBlocking {
        var reads = 0
        val seeking = mutableStateOf(false)
        fun row(scrolling: Boolean) = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitCoverStart(scrolling) { seeking.value }
            reads++
        }
        row(false)
        assertEquals(1, reads)
        row(true).cancelAndJoin()
        assertEquals(1, reads)
        seeking.value = true
        val retained = row(false)
        row(false).cancelAndJoin()
        assertEquals(1, reads)
        seeking.value = false
        Snapshot.sendApplyNotifications()
        withTimeout(2000) {
            retained.join()
            row(true).join()
        }
        assertEquals(3, reads)
    }
}
