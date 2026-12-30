package cn.flc.bk

import cn.flc.bk.player.Listening
import cn.flc.bk.player.PlayQueue
import cn.flc.bk.player.QueueSnapshot
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class HistorySyncTest {
    @Test fun applicationDefaultDoesNotOverrideAnOlderOptOutOrCorruptFlag() {
        assertTrue(historyEnabled(emptyMap<String, Boolean>()))
        assertTrue(historyEnabled(mapOf("a:uploadPlays" to true, "other" to false)))
        val mixed = mapOf("a:uploadPlays" to true, "b:uploadPlays" to false)
        assertFalse(historyEnabled(mixed))
        assertTrue(historyEnabled(mixed + ("syncPlayHistory" to true)))
        assertFalse(historyEnabled(mapOf("a:uploadPlays" to true, "syncPlayHistory" to false)))
        assertFalse(historyEnabled(mapOf("syncPlayHistory" to "invalid")))
        assertFalse(historyEnabled(mapOf("a:uploadPlays" to "invalid")))
    }

    private val online = Track("kg:1", "sample", audioId = "37")

    private fun Listening.saved() = QueueSnapshot(PlayQueue(listOf(online), 0),
        positionMs = elapsedMs, listenedMs = elapsedMs, reported = reported, covered = coverage(),
        syncElapsedMs = syncElapsedMs, syncReported = syncReported)

    private class Fixture(scope: CoroutineScope, var allowed: Boolean = false) {
        var active = true
        var fail = false
        val sent = mutableListOf<Pair<String, Long>>()
        var receive: suspend () -> Unit = {}
        val sync = HistorySync(
            CoroutineScope(scope.coroutineContext + SupervisorJob()), { active }, { allowed },
            { if (!fail) allowed = it; !fail },
            { id, time -> sent.add(id to time); receive() }
        )
        suspend fun ready() {
            withTimeout(2000) { while (sync.saving) yield() }
        }
    }

    @Test fun requiresSavedOptInAndAnOnlineCatalogueEvent() = runBlocking {
        val f = Fixture(this)
        val sync = f.sync
        try {
            sync.restore()
            f.ready()
            assertNull(sync.ticket(online, 7))
            f.fail = true
            sync.choose(true)
            f.ready()
            assertFalse(sync.enabled)
            assertNotNull(sync.feedback)
            f.fail = false
            sync.choose(true)
            assertNull(sync.ticket(online, 7))
            f.ready()
            assertTrue(f.allowed)
            listOf("local:", "cloud:", "other:").forEach { assertNull(sync.ticket(online.copy(id = it + "1"), 7)) }
            assertNull(sync.ticket(online.copy(uri = "content://example/1"), 7))
            listOf("", "01", "-8", "0", "9007199254740992").forEach {
                assertNull(sync.ticket(online.copy(audioId = it), 7))
            }
            assertNull(sync.ticket(online, 0))
            assertNull(sync.ticket(online, 100_000_000_000L))
            assertNotNull(sync.ticket(online, 7))
        } finally { sync.close() }
    }

    @Test fun consumesOnceEvenWhenTheReplyIsUnknown() = runBlocking {
        val f = Fixture(this, true)
        try {
            f.sync.restore()
            f.ready()
            f.receive = { error("ambiguous") }
            val event = checkNotNull(f.sync.ticket(online, 8))
            f.sync.committed(event)
            yield()
            f.sync.committed(event)
            yield()
            assertEquals(listOf("37" to 8L), f.sent)
            assertNotNull(f.sync.feedback)
        } finally { f.sync.close() }
    }

    @Test fun disabledSecondsNeverUploadAndLocalRecentsDoNotConsumeTheOnlineClaim() = runBlocking {
        for (off in listOf(29_000L, 30_000L)) {
            val f = Fixture(this)
            try {
                f.sync.restore()
                f.ready()
                val listen = Listening()
                listen.begin(0, 0, true, f.sync.consent(online))
                for (at in 1_000L..off step 1_000L) {
                    assertNull(listen.sample(at, at, true, consent = f.sync.consent(online)))
                    assertEquals(at == 30_000L, listen.claim(120_000L))
                }
                f.sync.choose(true)
                assertNull(f.sync.consent(online))
                f.ready()
                val period = checkNotNull(f.sync.consent(online))
                // The crossing tick includes off time. It may produce the local event only.
                assertNull(listen.sample(off + 1_000, off + 1_000, true, consent = period))
                assertEquals(off == 29_000L, listen.claim(120_000L))
                assertEquals(0L, listen.syncElapsedMs)
                assertFalse(listen.saved().canSync(online))
                assertNull(listen.finish(off + 2_000, off + 2_000, true, consent = period))
                val partial = listen.saved()
                assertEquals(1_000L, partial.syncElapsedMs)
                assertFalse(partial.syncReported)
                assertTrue(partial.reported)

                val resumed = QueueSnapshot.decode(partial.encode()).resumeListening()
                val start = partial.positionMs
                resumed.begin(0, start, true, period)
                for (at in 1_000L..28_000L step 1_000L) {
                    assertNull(resumed.sample(at, start + at, true, consent = period))
                    assertFalse(resumed.claim(120_000L))
                }
                assertTrue(resumed.nearClaim(120_000L, period))
                val claim = resumed.finish(29_000, start + 29_000, true, consent = period)
                assertSame(period, claim)
                assertFalse(resumed.claim(120_000L))
                val full = resumed.saved()
                assertTrue(full.canSync(online))
                val stored = QueueSnapshot.decode(full.encode("new"), partial.encodeProgress("old"))
                assertTrue(stored.syncReported)
                val delivered = CompletableDeferred<Unit>()
                f.receive = { delivered.complete(Unit) }
                f.sync.committed(checkNotNull(f.sync.ticket(online, 50, claim)))
                withTimeout(2_000) { delivered.await() }
                val cold = stored.resumeListening()
                cold.begin(0, stored.positionMs, true, period)
                assertNull(cold.finish(1_000, stored.positionMs + 1_000, true, consent = period))
                assertFalse(cold.claim(120_000L))
                assertEquals(listOf("37" to 50L), f.sent)
            } finally { f.sync.close() }
        }
    }

    @Test fun aFastOffOnDropsTheStraddlingIntervalAndOldLoginCannotClaimIt() = runBlocking {
        val first = Fixture(this, true)
        val other = Fixture(this, true)
        try {
            first.sync.restore()
            other.sync.restore()
            first.ready()
            other.ready()
            val listen = Listening()
            val before = checkNotNull(first.sync.consent(online))
            listen.begin(0, 0, true, before)
            assertNull(listen.sample(500, 500, true, consent = before, durationMs = 2_000))
            first.sync.choose(false)
            assertNull(first.sync.consent(online))
            first.ready()
            first.sync.choose(true)
            first.ready()
            val after = checkNotNull(first.sync.consent(online))
            assertNotSame(before, after)
            assertNull(first.sync.ticket(online, 2, before))
            assertNull(listen.sample(1_000, 1_000, true, consent = after, durationMs = 2_000))
            assertTrue(listen.claim(2_000))
            assertEquals(500L, listen.syncElapsedMs)
            val claim = listen.finish(1_500, 1_500, true, consent = after, durationMs = 2_000)
            assertSame(after, claim)
            assertNull(other.sync.ticket(online, 2, claim))
            first.active = false
            assertNull(first.sync.consent(online))
            assertNull(first.sync.ticket(online, 2, claim))
            assertTrue(first.sent.isEmpty())
            assertTrue(other.sent.isEmpty())
        } finally {
            first.sync.close()
            other.sync.close()
        }
    }

    @Test fun changingAccountOrConsentWhilePersistingDropsTheEvent() = runBlocking {
        val f = Fixture(this, true)
        try {
            f.sync.restore()
            f.ready()
            val before = checkNotNull(f.sync.ticket(online, 1))
            f.sync.choose(false)
            f.ready()
            f.sync.choose(true)
            f.ready()
            f.sync.committed(before)
            val another = checkNotNull(f.sync.ticket(online, 2))
            f.active = false
            f.sync.committed(another)
            assertNull(f.sync.ticket(online, 3))
            f.active = true
            f.sync.committed(another)
            yield()
            assertTrue(f.sent.isEmpty())
        } finally { f.sync.close() }
    }

    @Test fun retryFailedOptOutNeverReopensAnUploadWindow() = runBlocking {
        val f = Fixture(this, true)
        try {
            f.sync.restore()
            f.ready()
            val old = checkNotNull(f.sync.ticket(online, 10))
            f.fail = true
            f.sync.choose(false)
            f.ready()
            assertTrue(f.allowed)
            assertTrue(f.sync.disablePending)
            assertFalse(f.sync.enabled)
            assertNull(f.sync.ticket(online, 11))
            f.fail = false
            f.sync.choose(false)
            assertNull(f.sync.ticket(online, 12))
            f.ready()
            assertFalse(f.allowed)
            assertFalse(f.sync.disablePending)
            assertNull(f.sync.feedback)
            f.sync.restore()
            f.ready()
            f.sync.committed(old)
            yield()
            assertFalse(f.sync.enabled)
            assertNull(f.sync.ticket(online, 13))
            assertTrue(f.sent.isEmpty())
        } finally { f.sync.close() }
    }

    @Test fun switchingOffCancelsRunningAndQueuedRequestsEvenIfSavingFails() = runBlocking {
        val f = Fixture(this, true)
        try {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            f.receive = {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            f.sync.restore()
            f.ready()
            f.sync.committed(checkNotNull(f.sync.ticket(online, 1)))
            withTimeout(2000) { entered.await() }
            f.sync.committed(checkNotNull(f.sync.ticket(online, 2)))
            yield()
            f.fail = true
            f.sync.choose(false)
            withTimeout(2000) { cancelled.await() }
            f.ready()
            assertFalse(f.sync.enabled)
            assertNotNull(f.sync.feedback)
            assertEquals(listOf("37" to 1L), f.sent)
        } finally { f.sync.close() }
    }
}
