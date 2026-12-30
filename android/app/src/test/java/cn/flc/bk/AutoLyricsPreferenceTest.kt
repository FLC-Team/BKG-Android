package cn.flc.bk

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Synthetic preference storage: no Android settings, playback service or personal data. */
class AutoLyricsPreferenceTest {
    @Test fun initialObservationAndRetryKeepUnknownValuesOffAndCacheTheConfirmedRead() = runBlocking {
        var reads = 0
        val setting = AutoLyricsPreference({ if (++reads == 1) null else true }, { error("unexpected write") })
        assertEquals(AutoLyricsStatus.LOADING, setting.state.value)
        setting.load()
        assertEquals(AutoLyricsStatus.UNAVAILABLE, setting.state.value)
        repeat(3) { setting.load() }
        assertEquals(1, reads)
        setting.load(retry = true)
        assertEquals(AutoLyricsStatus.ON, setting.state.value)
        repeat(10) { setting.load() }
        assertEquals(2, reads)
    }

    @Test fun failedSwitchCannotEnableAutomaticOpeningOrInvalidateTheLastConfirmedValue() = runBlocking {
        var stored = false
        val setting = AutoLyricsPreference({ stored }, { next ->
            stored = next
            !next
        })
        setting.load()
        assertEquals(RestoreResult.REVERTED, setting.save(false, true))
        assertFalse(stored)
        assertEquals(AutoLyricsStatus.OFF, setting.state.value)
        val uncertain = AutoLyricsPreference({ true }, { false })
        uncertain.load()
        assertEquals(RestoreResult.INCOMPLETE, uncertain.save(true, false))
        assertEquals(AutoLyricsStatus.UNAVAILABLE, uncertain.state.value)
        uncertain.load()
        assertNull(uncertain.save(true, false))
        assertEquals(AutoLyricsStatus.UNAVAILABLE, uncertain.state.value)
    }

    @Test fun twoFileRestorePublishesOnlyTheFinalCommitAndRejectsStaleTapsAndPreviews() = runBlocking {
        val initial = DevicePreferences(autoLyrics = false)
        val active = initial.copy(autoLyrics = true)
        val review = PreferenceReview(initial, ImportedPreferences(active))
        var stored = initial
        var writes = 0
        val setting = AutoLyricsPreference({ stored.autoLyrics }, {
            writes++
            stored = stored.copy(autoLyrics = it)
            true
        })
        setting.load()
        assertEquals(RestoreResult.REVERTED, saveReview(review, { stored }, setting) {
            stored = it
            assertEquals(AutoLyricsStatus.OFF, setting.state.value)
            it == initial
        })
        assertEquals(initial, stored)
        assertEquals(AutoLyricsStatus.OFF, setting.state.value)

        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val imported = async(Dispatchers.IO) {
            saveReview(review, { stored }, setting) {
                stored = it
                entered.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                true
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val tap = async(start = CoroutineStart.UNDISPATCHED) { setting.save(false, true) }
        try {
            assertFalse(tap.isCompleted)
            assertEquals(AutoLyricsStatus.OFF, setting.state.value)
        } finally {
            finish.countDown()
        }
        assertEquals(RestoreResult.SAVED, imported.await())
        assertNull(tap.await())
        assertEquals(0, writes)
        assertEquals(AutoLyricsStatus.ON, setting.state.value)
        val stale = PreferenceReview(active, ImportedPreferences(active.copy(smooth = false)))
        assertEquals(RestoreResult.SAVED, setting.save(true, false))
        assertNull(saveReview(stale, { stored }, setting) { error("stale import") })
        assertEquals(initial, stored)
        assertEquals(AutoLyricsStatus.OFF, setting.state.value)
    }
}
