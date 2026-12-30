package cn.flc.bk.lyrics

import cn.flc.bk.player.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.ApiException

/** Serialized synthetic observers represent the activity and overlay on the main looper. */
class SharedLyricSourceTest {
    private val track = Track("demo", "合成样本")
    private val account = Any()

    private fun document(version: String, online: Boolean = false) =
        LyricDocument(version, LyricTimeline(listOf(LyricLine(0, "样本 $version"))), online)

    private class Window(scope: CoroutineScope, changes: Flow<LyricRead>) {
        private val frames = Channel<LyricRead>(Channel.UNLIMITED)
        private val observer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            changes.collect { frames.send(it) }
        }
        suspend fun next() = withTimeout(5_000) { frames.receive() }
        suspend fun checked(): LyricRead {
            assertTrue(next() is LyricChecking)
            return next()
        }
        fun noUpdate() = frames.tryReceive().isFailure
        suspend fun close() = observer.cancelAndJoin()
    }

    @Test fun onlyVerifiedInstrumentalsAreSharedWithoutRetryUntilTheVersionChanges() = runBlocking {
        val reports = mutableListOf<Exception>()
        val source = SharedLyricSource(this) { reports += it }
        var reads = 0
        fun attach() = Window(this, source.observe(account, track, 1, { true }) {
            reads++
            throw IllegalStateException("纯音乐，请欣赏", ApiException.Instrumental())
        })
        val page = attach()
        val notice = page.checked() as LyricUnavailable
        assertTrue(notice.instrumental)
        assertEquals("纯音乐，请欣赏", notice.message)
        val overlay = attach()
        assertSame(notice, overlay.next())
        page.close()
        overlay.close()
        val reopened = attach()
        assertSame(notice, reopened.next())
        reopened.close()
        assertEquals(1, reads)
        assertTrue(reports.isEmpty())

        val manual = document("user")
        val edited = Window(this, source.observe(account, track, 2, { true }) { manual })
        assertSame(manual, edited.checked())
        assertFalse(source.current(notice))
        edited.close()

        repeat(2) {
            val missing = Window(this, source.observe(account, track, 3, { true }) {
                throw IllegalStateException("暂无匹配歌词", ApiException.NoLyrics())
            })
            assertFalse((missing.checked() as LyricUnavailable).instrumental)
            missing.close()
        }
        assertEquals(2, reports.size)
    }

    @Test fun backgroundRefreshSharesOneRequestAndKeepsTheLastVersionOnFailure() = runBlocking {
        for (fail in listOf(false, true)) {
            val errors = mutableListOf<Exception>()
            val source = SharedLyricSource(this) { errors += it }
            val cached = document("old", true)
            val updated = document("new", true)
            val release = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()
            var reads = 0
            fun attach() = Window(this, source.observe(account, track, 1, { true }) {
                reads++
                LyricUpdate(cached) {
                    release.await()
                    done.complete(Unit)
                    if (fail) throw LyricProblem("获取失败")
                    updated
                }
            })
            val foreground = attach()
            assertSame(cached, foreground.checked())
            val floating = attach()
            assertSame(cached, floating.next())
            assertEquals(1, reads)
            release.complete(Unit)
            withTimeout(5_000) { done.await() }
            if (fail) {
                assertEquals(1, errors.size)
                assertTrue(source.current(cached))
                assertTrue(foreground.noUpdate() && floating.noUpdate())
            } else {
                assertSame(updated, foreground.next())
                assertSame(updated, floating.next())
                assertFalse(source.current(cached))
            }
            foreground.close()
            floating.close()
            val reopened = attach()
            assertSame(if (fail) cached else updated, reopened.next())
            assertEquals(1, reads)
            reopened.close()
        }
    }

    @Test fun reopeningAfterTheLastReaderCancelsARefreshRestartsItOnlyOnce() = runBlocking {
        val source = SharedLyricSource(this) { throw it }
        val cached = document("cached", true)
        val updated = document("updated", true)
        val firstStopped = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var refreshes = 0
        fun attach() = Window(this, source.observe(account, track, 1, { true }) {
            LyricUpdate(cached) {
                val attempt = ++refreshes
                try {
                    release.await()
                    updated
                } finally {
                    if (attempt == 1) firstStopped.complete(Unit)
                }
            }
        })
        val first = attach()
        assertSame(cached, first.checked())
        val overlay = attach()
        assertSame(cached, overlay.next())
        first.close()
        assertFalse(firstStopped.isCompleted)
        overlay.close()
        withTimeout(5_000) { firstStopped.await() }
        val reopened = attach()
        assertSame(cached, reopened.checked())
        val secondOverlay = attach()
        assertSame(cached, secondOverlay.next())
        release.complete(Unit)
        assertSame(updated, reopened.next())
        assertSame(updated, secondOverlay.next())
        reopened.close()
        secondOverlay.close()
        val completed = attach()
        assertSame(updated, completed.next())
        assertEquals(2, refreshes)
        completed.close()
    }

    @Test fun aLateCancelledRefreshCannotReplaceTheReopenedResult() = runBlocking {
        val source = SharedLyricSource(this) { throw it }
        val cached = document("cached", true)
        val fresh = document("fresh", true)
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Job>()
        val late = Window(this, source.observe(account, track, 1, { true }) {
            LyricUpdate(cached) {
                started.complete(currentCoroutineContext().job)
                withContext(NonCancellable) { release.await() }
                document("stale", true)
            }
        })
        try {
            assertSame(cached, late.checked())
            late.close()
            val next = Window(this, source.observe(account, track, 1, { true }) { fresh })
            assertSame(fresh, next.checked())
            next.close()
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { started.await().join() }
        assertTrue(source.current(fresh))
    }

    @Test fun aBlockedRecheckSuspendsTheOldDocumentOnBothSurfacesUntilItIsVerified() = runBlocking {
        val source = SharedLyricSource(this) { throw it }
        val document = document("local")
        val release = CompletableDeferred<Unit>()
        val floating = Window(this, source.observe(account, track, 1, { true }) { document })
        assertSame(document, floating.checked())
        val reopened = Window(this, source.observe(account, track, 1, { true }) { previous ->
            assertSame(document, previous)
            release.await()
            document
        })
        try {
            val check = reopened.next()
            assertTrue(check is LyricChecking)
            assertSame(check, floating.next())
            assertTrue(source.current(check))
            assertFalse(source.current(document))
            assertTrue(floating.noUpdate())
            assertTrue(reopened.noUpdate())
        } finally {
            release.complete(Unit)
        }
        assertSame(document, floating.next())
        assertSame(document, reopened.next())
        assertTrue(source.current(document))
        floating.close()
        reopened.close()
    }

    @Test fun foregroundChangesAndRetryReachTheSameVisibleOverlayAfterAccessLoss() = runBlocking {
        val reports = mutableListOf<Exception>()
        val source = SharedLyricSource(this) { reports += it }
        val original = document("first")
        val changed = document("second")
        val restored = document("third")
        var response: LyricDocument? = original
        var reads = 0
        fun attach() = Window(this, source.observe(account, track, 1, { true }) { previous ->
            reads++
            if (response === changed) assertSame(original, previous)
            response ?: throw LyricProblem("权限已撤销")
        })
        val floating = attach()
        assertSame(original, floating.checked())
        response = changed
        val foreground = attach()
        assertSame(changed, foreground.checked())
        assertSame(changed, floating.checked())
        foreground.close()
        response = null
        val reopened = attach()
        val problem = reopened.checked() as LyricUnavailable
        assertSame(problem, floating.checked())
        assertEquals("权限已撤销", problem.message)
        assertFalse(source.current(changed))
        reopened.close()
        response = restored
        val retry = attach()
        assertSame(restored, retry.checked())
        assertSame(restored, floating.checked())
        assertFalse(source.current(problem))
        assertEquals(4, reads)
        assertEquals(1, reports.size)
        retry.close()
        floating.close()
    }

    @Test fun aSharedReadSurvivesItsFirstWindowLeavingAndRetainsOnlyOnlineSuccess() = runBlocking {
        val source = SharedLyricSource(this) { throw it }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val accepted = document("parsed", online = true)
        var reads = 0
        fun attach() = Window(this, source.observe(account, track, 1, { true }) {
            reads++
            started.complete(Unit)
            release.await()
            accepted
        })
        val first = attach()
        withTimeout(5_000) { started.await() }
        val second = attach()
        first.close()
        release.complete(Unit)
        assertSame(accepted, second.checked())
        second.close()
        val reentered = attach()
        assertSame(accepted, reentered.next())
        assertEquals(1, reads)
        reentered.close()
        val edited = document("manual")
        val manual = Window(this, source.observe(account, track, 2, { true }) { edited })
        assertSame(edited, manual.checked())
        assertFalse(source.current(accepted))
        manual.close()
        assertFalse(source.current(edited))
    }

    @Test fun aLateBlockedReaderCannotReplaceAReopenedWindowOrAnotherSelection() = runBlocking {
        data class Login(val owner: String)
        val originalLogin = Login("same")
        val source = SharedLyricSource(this) { throw it }
        for (reason in listOf("detached", "relogin", "other track", "manual version")) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            val old = document("old $reason")
            val new = document("new $reason")
            val first = Window(this, source.observe(originalLogin, track, 7, { true }) {
                started.complete(Unit)
                withContext(NonCancellable) {
                    release.await()
                    finished.complete(Unit)
                }
                old
            })
            withTimeout(5_000) { started.await() }
            assertTrue(first.next() is LyricChecking)
            val login = if (reason == "relogin") Login("same") else originalLogin
            val next = if (reason == "other track") track.copy(id = "other") else track
            val revision = if (reason == "manual version") 8 else 7
            if (reason == "detached") withTimeout(5_000) { first.close() }
            val replacement = Window(this, source.observe(login, next, revision, { true }) { new })
            try {
                assertSame(new, replacement.checked())
                assertFalse(finished.isCompleted)
            } finally {
                release.complete(Unit)
            }
            withTimeout(5_000) { finished.await() }
            assertTrue(source.current(new))
            assertFalse(source.current(old))
            assertTrue(first.noUpdate())
            assertTrue(replacement.noUpdate())
            first.close()
            replacement.close()
        }
    }

    @Test fun aRetiredLoginCannotUseAnEqualOwnerCacheOrDisplaceAnActiveReader() = runBlocking {
        data class Login(val owner: String)
        val source = SharedLyricSource(this) { throw it }
        val old = Login("owner")
        val first = document("old", online = true)
        val accepted = Window(this, source.observe(old, track, 1, { true }) { first })
        assertSame(first, accepted.checked())
        accepted.close()
        val current = Login("owner")
        val next = document("current", online = true)
        val replacement = Window(this, source.observe(current, track, 1, { true }) { next })
        assertSame(next, replacement.checked())
        val late = Window(this, source.observe(old, track, 1, { false }) { error("Retired account read") })
        assertTrue(late.noUpdate())
        assertTrue(source.current(next))
        assertFalse(source.current(first))
        late.close()
        replacement.close()
    }

    @Test fun editingAnOffscreenRecordingEvictsOnlyItsOwnRetainedOnlineResult() = runBlocking {
        data class Login(val owner: String)
        val session = Login("same")
        val source = SharedLyricSource(this) { throw it }
        val row = track.copy(id = "kg:sample:2:3:entry:7")
        val duplicate = track.copy(id = "kg:sample:2:3:entry:8")
        val parsed = document("old", online = true)
        val opened = Window(this, source.observe(session, row, 1, { true }) { parsed })
        assertSame(parsed, opened.checked())
        source.forget(session, track)
        source.forget(Login("same"), row)
        assertTrue(source.current(parsed))
        assertTrue(opened.noUpdate())
        opened.close()
        assertTrue(source.current(parsed))
        source.forget(session, duplicate)
        assertFalse(source.current(parsed))
        val local = document("local")
        val resumed = Window(this, source.observe(session, row, 1, { true }) { previous ->
            assertNull(previous)
            local
        })
        assertSame(local, resumed.checked())
        resumed.close()
    }

    @Test fun anInFlightReadCannotRefillTheCacheAfterEditingTheSameRecording() = runBlocking {
        val source = SharedLyricSource(this) { throw it }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val stale = document("stale", online = true)
        val old = Window(this, source.observe(account, track, 1, { true }) {
            started.complete(Unit)
            withContext(NonCancellable) {
                release.await()
                finished.complete(Unit)
            }
            stale
        })
        withTimeout(5_000) { started.await() }
        assertTrue(old.next() is LyricChecking)
        source.forget(account, track)
        val local = document("local")
        val resumed = Window(this, source.observe(account, track, 1, { true }) { local })
        try {
            assertSame(local, resumed.checked())
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { finished.await() }
        assertFalse(source.current(stale))
        assertTrue(source.current(local))
        assertTrue(old.noUpdate())
        old.close()
        resumed.close()
    }

    @Test fun duplicateOccurrencesCanShareButAReplacedLocalGrantRequiresAnotherCheck() = runBlocking {
        val source = SharedLyricSource(this) { throw it }
        val row = track.copy(id = "kg:demo:5:7:entry:1")
        val duplicate = row.copy(id = "kg:demo:5:7:entry:2")
        val parsed = document("shared", online = true)
        val first = Window(this, source.observe(account, row, 1, { true }) { parsed })
        assertSame(parsed, first.checked())
        first.close()
        val second = Window(this, source.observe(account, duplicate, 1, { true }) { error("Duplicate read") })
        assertSame(parsed, second.next())
        second.close()
        val local = track.copy(id = "local:example", uri = "content://example/old")
        val changed = local.copy(uri = "content://example/replacement")
        assertFalse(local.sharesLyricsWith(changed))
        val original = document("original")
        val oldWindow = Window(this, source.observe(account, local, 1, { true }) { original })
        assertSame(original, oldWindow.checked())
        val next = document("replacement")
        val newWindow = Window(this, source.observe(account, changed, 1, { true }) { previous ->
            assertNull(previous)
            next
        })
        assertSame(next, newWindow.checked())
        assertTrue(oldWindow.noUpdate())
        oldWindow.close()
        newWindow.close()
    }
}
