package cn.flc.bk

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class LibraryReadTest {
    private fun exercise(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(5_000) {
            val owner = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            try { owner.block() } finally { owner.coroutineContext.job.cancelAndJoin() }
        }
    }

    @Test fun firstOpenCanFailAndRetryToAnActualEmptyShelf() = exercise {
        var opens = 0
        val reports = mutableListOf<Exception>()
        val state = observeLibrary(this, "本地音乐", { true }, report = { reports.add(it) }) {
            if (++opens == 1) throw IOException("private file details")
            flowOf(emptyList<String>())
        }
        launch(start = CoroutineStart.UNDISPATCHED) { state.collect() }
        val failed = state.first { it.issue != null }
        assertFalse(failed.loading)
        assertFalse(failed.available)
        assertNull(failed.value)
        val issue = checkNotNull(failed.issue)
        assertFalse(issue.retained)
        assertFalse(issue.message.contains("private"))
        assertTrue(reports.single() is IOException)
        issue.retry()
        issue.retry()
        assertTrue(state.first { it.available }.value!!.isEmpty())
        assertEquals(2, opens)
    }

    @Test fun failedRefreshKeepsTheLastValueUntilAConfirmedReplacement() = exercise {
        var opens = 0
        val gate = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        val original = listOf("a", "b")
        val state = observeLibrary(this, "最近播放", { true }, report = {}) {
            flow {
                when (++opens) {
                    1 -> { emit(original); gate.await(); throw IOException("read") }
                    2 -> throw IOException("busy")
                    else -> { next.await(); emit(listOf("c")) }
                }
            }
        }
        launch(start = CoroutineStart.UNDISPATCHED) { state.collect() }
        assertSame(original, state.first { it.available }.value)
        gate.complete(Unit)
        val first = checkNotNull(state.first { it.issue != null }.issue)
        assertTrue(first.retained)
        first.retry()
        val again = state.first { it.issue != null && !it.issue.retrying && it.issue !== first }
        assertSame(original, again.value)
        assertFalse(again.available)
        first.retry()
        yield()
        assertEquals(2, opens)
        checkNotNull(again.issue).retry()
        assertSame(original, state.first { it.issue?.retrying == true }.value)
        next.complete(Unit)
        assertEquals(listOf("c"), state.first { it.available }.value)
        assertEquals(3, opens)
    }

    @Test fun cancelledAndReplacedSessionsCannotPublishOrRetry() = exercise {
        var firstCurrent = true
        var opened = 0
        val old = observeLibrary(this, "本机喜欢", { firstCurrent }, report = {}) {
            flow { opened++; emit("first"); throw IOException() }
        }
        launch(start = CoroutineStart.UNDISPATCHED) { old.collect() }
        val issue = checkNotNull(old.first { it.issue != null }.issue)
        firstCurrent = false
        issue.retry()
        val second = observeLibrary(this, "本机喜欢", { true }, report = {}) { flowOf("second") }
        assertEquals("second", second.first { it.available }.value)
        assertEquals(1, opened)
        var reported = false
        val stopped = CompletableDeferred<Unit>()
        val cancelled = observeLibrary<String>(this, "音乐库", { true }, report = { reported = true }) {
            flow { stopped.complete(Unit); throw CancellationException("gone") }
        }
        launch(start = CoroutineStart.UNDISPATCHED) { cancelled.collect() }
        stopped.await()
        yield()
        assertFalse(reported)
        assertNull(cancelled.value.issue)
    }

    @Test fun lastSubscriberReleasesRowsAndReturningOpensANewRead() = exercise {
        var opens = 0
        val closed = CompletableDeferred<Unit>()
        val state = observeLibrary(this, "最近播放", { true }, report = {}) {
            flow {
                try { emit(++opens); awaitCancellation() } finally { closed.complete(Unit) }
            }
        }
        val one = launch(start = CoroutineStart.UNDISPATCHED) { state.collect() }
        val two = launch(start = CoroutineStart.UNDISPATCHED) { state.collect() }
        assertEquals(1, state.first { it.available }.value)
        one.cancelAndJoin()
        yield()
        assertFalse(closed.isCompleted)
        two.cancelAndJoin()
        closed.await()
        while (!state.value.loading) yield()
        assertEquals(2, state.first { it.available }.value)
    }

    @Test fun smallHomePreviewSurvivesSubscriptionRestartButIsNotSharedBetweenReaders() = exercise {
        var opens = 0
        val closed = CompletableDeferred<Unit>()
        val home = observeLibrary(this, "首页", { true }, keepPreview = true, report = {}) {
            flow {
                if (++opens > 1) throw IOException("offline")
                try { emit("saved"); awaitCancellation() } finally { closed.complete(Unit) }
            }
        }
        assertEquals("saved", home.first { it.available }.value)
        closed.await()
        val retained = home.first { it.issue != null }
        assertTrue(retained.issue!!.retained)
        assertEquals("saved", retained.value)
        val fresh = observeLibrary<String>(this, "首页", { true }, keepPreview = true, report = {}) {
            throw IOException("missing")
        }
        assertNull(fresh.first { it.issue != null }.value)
    }
}
