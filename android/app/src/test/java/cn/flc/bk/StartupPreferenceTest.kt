package cn.flc.bk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Test next-launch choices using isolated, in-memory preference files. */
class StartupPreferenceTest {
    @Test fun localDamageFallsBackWithoutLoggingTheStoredTextOrAnExceptionMessage() {
        val messages = mutableListOf<String>()
        fun read(block: () -> String?) = storedStartupPage(block) { messages += it }
        assertEquals(StartupPage.HOME, read { null })
        for (page in StartupPage.entries) assertEquals(page, read { page.value })
        assertTrue(messages.isEmpty())
        assertEquals(StartupPage.HOME, read { "private text" })
        assertEquals(StartupPage.HOME, read { throw ClassCastException("private text") })
        assertNull(read { throw IllegalStateException("private text") })
        assertNull(read { throw java.io.IOException("private text") })
        assertEquals(listOf("invalid page", "ClassCastException", "IllegalStateException", "IOException"), messages)
        assertThrows(CancellationException::class.java) { read { throw CancellationException() } }
    }

    @Test fun readFailureCanOpenHomeButCannotOverwriteAnUnknownPreference() = runBlocking {
        var stored: StartupPage? = null
        val preference = StartupPreference({ stored }) { error("unreadable preference overwritten") }
        assertEquals(StartupPage.HOME, preference.load())
        assertNull(preference.state.value)
        assertEquals(RestoreResult.INCOMPLETE, preference.save(StartupPage.HOME, StartupPage.LOCAL))
        stored = StartupPage.FAVORITES
        assertNull(preference.save(StartupPage.HOME, StartupPage.LOCAL))
        assertEquals(StartupPage.FAVORITES, preference.state.value)
        assertEquals(StartupPage.FAVORITES, preference.load())
    }

    @Test fun failedChoiceRollsBackAndAnOlderBackupReviewCannotOverwriteARetry() = runBlocking {
        val initial = DevicePreferences(startupPage = StartupPage.LOCAL)
        val review = PreferenceReview(initial, ImportedPreferences(initial.copy(autoLyrics = !initial.autoLyrics)))
        var stored = initial
        var reject = true
        val setting = StartupPreference({ stored.startupPage }) { value ->
            stored = stored.copy(startupPage = value)
            !reject || value == StartupPage.LOCAL
        }
        assertEquals(StartupPage.LOCAL, setting.load())
        assertEquals(RestoreResult.REVERTED, setting.save(StartupPage.LOCAL, StartupPage.LOCAL_LIKES))
        assertEquals(initial, stored)
        assertEquals(StartupPage.LOCAL, setting.state.value)
        reject = false
        assertEquals(RestoreResult.SAVED, setting.save(StartupPage.LOCAL, StartupPage.LOCAL_LIKES))
        assertNull(saveReview(review, { stored }, startup = setting) { error("stale preview") })
        assertEquals(StartupPage.LOCAL_LIKES, setting.state.value)
        assertEquals(StartupPage.LOCAL_LIKES, setting.load())
    }

    @Test fun failedRollbackRequiresAReadBeforeAnotherTapCanCommit() = runBlocking {
        var writes = 0
        val setting = StartupPreference({ StartupPage.LOCAL }) {
            writes++
            false
        }
        setting.load()
        assertEquals(RestoreResult.INCOMPLETE, setting.save(StartupPage.LOCAL, StartupPage.FAVORITES))
        assertNull(setting.state.value)
        assertNull(setting.save(StartupPage.LOCAL, StartupPage.HOME))
        assertEquals(2, writes)
        assertEquals(StartupPage.LOCAL, setting.load())
    }

    @Test fun launchAndStaleTapWaitUntilTheImportFinishesIncludingRollback() = runBlocking {
        val baseline = DevicePreferences(startupPage = StartupPage.LOCAL_LIKES)
        val target = baseline.copy(startupPage = StartupPage.FAVORITES)
        val review = PreferenceReview(baseline, ImportedPreferences(target))
        var stored = baseline
        val setting = StartupPreference({ stored.startupPage }) { error("late tap") }
        setting.load()
        for (fail in listOf(true, false)) {
            val entered = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val applying = async(Dispatchers.IO) {
                saveReview(review, { stored }, startup = setting) { next ->
                    stored = next
                    if (next == target) {
                        entered.countDown()
                        check(finish.await(5, TimeUnit.SECONDS))
                    }
                    !fail || next == baseline
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val opening = async(start = CoroutineStart.UNDISPATCHED) { setting.load() }
            val late = if (fail) null else async(start = CoroutineStart.UNDISPATCHED) {
                setting.save(baseline.startupPage, StartupPage.HOME)
            }
            try {
                assertEquals(baseline.startupPage, setting.state.value)
                assertFalse(opening.isCompleted)
                if (late != null) assertFalse(late.isCompleted)
            } finally {
                finish.countDown()
            }
            assertEquals(if (fail) RestoreResult.REVERTED else RestoreResult.SAVED, applying.await())
            if (late != null) assertNull(late.await())
            val expected = if (fail) baseline.startupPage else target.startupPage
            assertEquals(expected, opening.await())
            assertEquals(expected, setting.state.value)
        }
    }
}
