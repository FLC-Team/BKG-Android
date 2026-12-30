package cn.flc.bk.player

import androidx.compose.ui.unit.LayoutDirection
import cn.flc.bk.RestoreResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class LyricPositionTest {
    @Test fun theStoredSideIsPhysicalEvenAfterChangingTheReadingDirection() {
        for (invalid in listOf(null, "", "LEFT", "start", " left", "right")) {
            assertEquals(LyricPosition.RIGHT, LyricPosition.from(invalid))
        }
        assertEquals(LyricPosition.LEFT, LyricPosition.from("left"))
        assertTrue(LyricPosition.LEFT.firstIn(LayoutDirection.Ltr))
        assertFalse(LyricPosition.LEFT.firstIn(LayoutDirection.Rtl))
        assertFalse(LyricPosition.RIGHT.firstIn(LayoutDirection.Ltr))
        assertTrue(LyricPosition.RIGHT.firstIn(LayoutDirection.Rtl))
    }

    @Test fun aFailedCommitRestoresThePriorValueIncludingAnAbsentKey() = runBlocking {
        for (before in listOf(null, "left", "right")) {
            var memory = before
            val writes = mutableListOf<String?>()
            val store = LyricPositionStore({ memory }, { candidate ->
                // Android updates the in-process map even when writing the file fails.
                memory = candidate
                writes.add(candidate)
                writes.size != 1
            }, Mutex())
            store.reload()
            val next = if (before == "left") "right" else "left"
            assertEquals(RestoreResult.REVERTED, store.swap())
            assertEquals(listOf(next, before), writes)
            assertEquals(before, memory)
            assertEquals(LyricPosition.from(before), store.current.value)
            assertEquals(RestoreResult.SAVED, store.swap())
            assertEquals(next, memory)
            assertEquals(LyricPosition.from(next), store.current.value)
        }
    }

    @Test fun failedRollbackNeverAnnouncesTheRequestedSideAsSaved() = runBlocking {
        var memory: String? = "left"
        val store = LyricPositionStore({ memory }, { memory = it; false }, Mutex())
        assertEquals(RestoreResult.INCOMPLETE, store.swap())
        assertEquals("left", memory)
        assertEquals(LyricPosition.LEFT, store.current.value)
    }

    @Test fun twoWindowsInvertEveryAcceptedTapAndRereadImportedChangesUnderTheSameLock() = runBlocking {
        val lock = Mutex()
        val confirmed = MutableStateFlow<LyricPosition?>(null)
        var memory: String? = null
        val writes = mutableListOf<String?>()
        val windows = List(2) {
            LyricPositionStore({ memory }, {
                memory = it
                writes.add(it)
                true
            }, lock, confirmed)
        }
        val results = List(30) { i -> async { windows[i % 2].swap() } }.awaitAll()
        assertTrue(results.all { it == RestoreResult.SAVED })
        assertEquals(List(30) { if (it % 2 == 0) "left" else "right" }, writes)
        assertTrue(windows.all { it.current.value == LyricPosition.RIGHT })
        lock.withLock { memory = "left" }
        // A tap may arrive after import committed but before the UI received the revision.
        windows[0].swap()
        assertEquals("right", memory)
        lock.withLock { memory = "left" }
        windows[0].reload()
        assertEquals(LyricPosition.LEFT, windows[1].current.value)
    }

    @Test fun closingThePlayerWhileWaitingForTheImportLockDoesNotLoseAnAcceptedSwap() = runBlocking {
        val lock = Mutex(locked = true)
        var memory: String? = null
        val store = LyricPositionStore({ memory }, { memory = it; true }, lock)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { store.swap() }
        job.cancel()
        lock.unlock()
        job.join()
        assertEquals("left", memory)
        assertEquals(LyricPosition.LEFT, store.current.value)
    }
}
