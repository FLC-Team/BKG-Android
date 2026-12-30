package cn.flc.bk.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class QualitySwitchTest {
    @Test fun anImportCanPublishWhileTheNextQualityChoiceWaitsForTheSameLock() = runBlocking {
        val lock = Mutex()
        val writes = mutableListOf<Pair<String, String>>()
        val current = QualityTarget()
        val changes = QualitySwitch({ current }, { old, new ->
            assertTrue(lock.isLocked)
            writes += old to new
            true
        }, lock) { assertTrue(it) }
        val next = lock.withLock {
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { changes.choose("flac") }
            assertTrue(writes.isEmpty())
            assertTrue(changes.restore("320"))
            waiting
        }
        assertTrue(next.await())
        assertEquals(listOf("320" to "flac"), writes)
        assertEquals("flac", changes.quality.value)
    }

    @Test fun aLateWriteOnlyUpdatesThePreferenceAfterReplacementOrExit() = runBlocking {
        for (replacement in listOf(QualityTarget(), null)) {
            var current: QualityTarget? = QualityTarget()
            val release = CompletableDeferred<Boolean>()
            val reloads = mutableListOf<Boolean>()
            val changes = QualitySwitch({ current }, { _, _ -> release.await() }) { reloads.add(it) }
            val job = async(start = CoroutineStart.UNDISPATCHED) { changes.choose("flac") }
            current = replacement
            // Another settings action may read the provisional SharedPreferences entry.
            assertFalse(changes.restore("flac"))
            assertEquals("128", changes.quality.value)
            release.complete(true)
            assertTrue(job.await())
            assertEquals("flac", changes.quality.value)
            assertEquals(listOf(false), reloads)
        }
    }

    @Test fun onlyTheLatestQueuedWriteCanReloadAndItKeepsItsOriginalTarget() = runBlocking {
        var current = QualityTarget()
        val gate = CompletableDeferred<Unit>()
        val writes = mutableListOf<Pair<String, String>>()
        val reloads = mutableListOf<Boolean>()
        val changes = QualitySwitch({ current }, { previous, value ->
            writes += previous to value
            gate.await()
            true
        }) { reloads.add(it) }
        val first = async(start = CoroutineStart.UNDISPATCHED) { changes.choose("320") }
        val skipped = async(start = CoroutineStart.UNDISPATCHED) { changes.choose("high") }
        val last = async(start = CoroutineStart.UNDISPATCHED) { changes.choose("flac") }
        current = QualityTarget()
        gate.complete(Unit)
        assertTrue(first.await() && skipped.await() && last.await())
        assertEquals(listOf("128" to "320", "320" to "flac"), writes)
        assertEquals(listOf(false, false), reloads)
        assertEquals("flac", changes.quality.value)
        // An explicit retry at the same quality is allowed for the new target.
        assertTrue(changes.choose("flac"))
        assertEquals(listOf(false, false, true), reloads)
    }

    @Test fun anIdleChoiceOrOldMenuCannotReloadTheNextSession() = runBlocking {
        val previous = QualityTarget()
        val current = QualityTarget()
        val reloads = mutableListOf<Boolean>()
        val changes = QualitySwitch({ current }, { _, _ -> true }) { reloads.add(it) }
        assertTrue(changes.choose("320", null))
        assertTrue(changes.choose("flac", previous))
        assertTrue(changes.choose("high", current))
        assertEquals(listOf(false, false, true), reloads)
    }

    @Test fun failedOrInvalidChoicesNeverReplaceTheSavedQualityOrTouchPlayback() = runBlocking {
        val current = QualityTarget()
        val writes = mutableListOf<Pair<String, String>>()
        val changes = QualitySwitch({ current }, { previous, value ->
            writes += previous to value
            false
        }) { fail("unexpected source update") }
        assertTrue(changes.restore("320"))
        assertFalse(changes.choose("invalid"))
        assertFalse(changes.choose("flac"))
        assertEquals(listOf("320" to "flac"), writes)
        assertEquals("320", changes.quality.value)
        assertFalse(changes.restore("320"))
        assertTrue(changes.restore(null))
        assertEquals("128", changes.quality.value)
    }
}
