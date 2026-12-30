package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class HomeRecommendationsTest {
    private val first = listOf("12", "23")
    private val second = first.reversed()
    private val third = listOf("37")
    private fun songs(name: String) = Results(listOf(Track(name, name)), total = 1, page = 1)
    private suspend fun CoroutineScope.finishReads() = coroutineContext.job.children.toList().joinAll()

    @Test fun titleSearchUsesJustThePublicSongNameAndKeepsVersionSuffixes() {
        val song = Track("kg:fixture:1", "  样本 - Live (第二版)  ", artist = "合成甲、合成乙", album = "合集")
        assertEquals("样本 - Live (第二版)", song.pickSearchWord())
        assertEquals("样".repeat(256), song.copy(title = "样".repeat(256)).pickSearchWord())
        for (title in listOf(" ", "-", "样".repeat(257), "https://example.invalid/fixture",
            "file:///private/sample", "token=fixture", "路径\n样本")) {
            assertNull(song.copy(title = title).pickSearchWord())
        }
        assertNull(song.copy(id = "local:fixture", uri = "content://fixture/sample").pickSearchWord())
        assertNull(song.copy(id = "cloud:fixture").pickSearchWord())
        assertNull(song.copy(cloudAudioId = "57").pickSearchWord())
        assertNull(song.copy(cloudName = "私有文件").pickSearchWord())
        assertNull(song.copy(id = "restricted:fixture").pickSearchWord())
    }

    @Test fun actionsRetireAfterEqualReplacementSeedChangeAndSignOut() = runBlocking {
        var active = true
        var fail = false
        val feed = HomeRecommendations(this, { active }) {
            if (fail) error("合成失败")
            songs("同名")
        }
        feed.observe(true, first)
        finishReads()
        val before = feed.data.tracks
        val row = before.single()
        assertTrue(feed.dataFor(first).acceptsPick(before, row))
        assertFalse(feed.dataFor(second).acceptsPick(before, row))
        fail = true
        feed.refresh()
        finishReads()
        assertNotNull(feed.data.error)
        assertTrue(feed.data.acceptsPick(before, row))
        fail = false
        feed.refresh()
        finishReads()
        val after = feed.data.tracks
        assertEquals(before, after)
        assertNotSame(before, after)
        assertFalse(feed.data.acceptsPick(before, row))
        assertFalse(feed.data.acceptsPick(after, row))
        assertTrue(feed.data.acceptsPick(after, after.single()))
        active = false
        assertFalse(feed.data.acceptsPick(after, after.single()))
    }

    @Test fun homeAndDetailsShareOneReadAndRememberAnEmptySuccess() = runBlocking {
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        val feed = HomeRecommendations(this, { true }) {
            calls++
            gate.await()
            if (calls == 1) Results(page = 1) else songs("换批")
        }
        feed.observe(false, first)
        feed.refresh()
        feed.reconnect()
        feed.observe(true, emptyList())
        feed.refresh()
        yield()
        assertEquals(0, calls)
        feed.observe(true, first)
        assertTrue(feed.dataFor(first).loading)
        yield()
        feed.observe(false, first)
        feed.observe(true, first)
        feed.refresh()
        feed.reconnect()
        feed.observe(false, first)
        gate.complete(Unit)
        finishReads()
        assertEquals(Results(page = 1), feed.dataFor(first))
        feed.refresh()
        feed.observe(true, first)
        feed.reconnect()
        finishReads()
        assertEquals(1, calls)
        feed.refresh()
        feed.refresh()
        finishReads()
        assertEquals(2, calls)
        assertEquals(songs("换批"), feed.data)
    }

    @Test fun aQueuedVisitCannotStartAfterLeavingAndNeedsNoTimerToResume() = runBlocking {
        val requests = mutableListOf<List<String>>()
        val feed = HomeRecommendations(this, { true }) { requests.add(it); songs("新") }
        feed.observe(true, first)
        feed.observe(false, first)
        finishReads()
        assertTrue(requests.isEmpty())
        assertEquals(Results(), feed.data)
        feed.observe(true, first)
        finishReads()
        assertEquals(listOf(first), requests)
        // The UI can read the new favorites before the observer delivers the change.
        assertEquals(Results(), feed.dataFor(second))
        feed.observe(false, second)
        assertEquals(Results(), feed.dataFor(first))
        assertEquals(Results(), feed.data)
        feed.observe(true, second)
        finishReads()
        assertEquals(listOf(first, second), requests)
    }

    @Test fun onlyTheLatestOrderedSeedSnapshotRunsAfterTheInFlightRequest() = runBlocking {
        val requests = mutableListOf<List<String>>()
        val gate = CompletableDeferred<Unit>()
        val feed = HomeRecommendations(this, { true }) { ids ->
            requests.add(ids)
            if (ids == first) {
                gate.await()
                error("旧请求失败")
            }
            songs(ids.first())
        }
        feed.observe(true, first)
        yield()
        feed.observe(true, second)
        feed.refresh()
        val mutable = third.toMutableList()
        feed.observe(true, mutable)
        mutable.clear()
        yield()
        assertEquals(listOf(first), requests)
        assertTrue(feed.dataFor(third).loading)
        assertEquals(Results(), feed.dataFor(first))
        gate.complete(Unit)
        finishReads()
        assertEquals(listOf(first, third), requests)
        assertEquals(songs("37"), feed.dataFor(third))
    }

    @Test fun hiddenOrUnverifiedFavoritesRetireOldReadsEvenWhenTheIdsReturn() = runBlocking {
        val requests = mutableListOf<List<String>>()
        val gate = CompletableDeferred<Unit>()
        val feed = HomeRecommendations(this, { true }) {
            requests.add(it)
            gate.await()
            songs("第" + requests.size + "批")
        }
        feed.observe(true, first)
        yield()
        feed.observe(true, second)
        feed.observe(false, second)
        gate.complete(Unit)
        finishReads()
        assertEquals(listOf(first), requests)
        assertEquals(Results(), feed.data)
        feed.observe(true, second)
        finishReads()
        assertEquals(songs("第2批"), feed.data)
        feed.observe(true, emptyList())
        assertEquals(Results(), feed.data)
        feed.observe(true, second)
        finishReads()
        assertEquals(songs("第3批"), feed.data)
    }

    @Test fun aFailedRefreshKeepsOnlyCurrentRowsAndDefersHiddenRecovery() = runBlocking {
        var calls = 0
        val feed = HomeRecommendations(this, { true }) {
            when (++calls) {
                1 -> songs("原批")
                2 -> error("暂时离线")
                3 -> songs("新批")
                else -> throw java.io.IOException("private transport detail")
            }
        }
        feed.observe(true, first)
        finishReads()
        feed.refresh()
        assertEquals(songs("原批").copy(loading = true), feed.data)
        finishReads()
        assertEquals(songs("原批").copy(error = "暂时离线"), feed.data)
        feed.observe(false, first)
        feed.reconnect()
        feed.reconnect()
        finishReads()
        assertEquals(2, calls)
        feed.observe(true, first)
        finishReads()
        assertEquals(songs("新批"), feed.data)
        feed.reconnect()
        feed.observe(true, second)
        finishReads()
        assertEquals(4, calls)
        assertTrue(feed.data.tracks.isEmpty())
        assertEquals("为你精选暂时不可用，请重试", feed.data.error)
        feed.reconnect()
        feed.reconnect()
        finishReads()
        assertEquals(5, calls)
    }

    @Test fun incompletePagesAndCancelledRefreshDoNotReplaceTheLastCompleteBatch() = runBlocking {
        var calls = 0
        val feed = HomeRecommendations(this, { true }) {
            when (++calls) {
                1 -> songs("完整")
                2 -> throw CancellationException("cancelled")
                3 -> songs("缺页").copy(total = 2)
                4 -> songs("缺行").copy(received = 2)
                else -> Results(page = 1)
            }
        }
        feed.observe(true, first)
        finishReads()
        feed.refresh()
        finishReads()
        assertEquals(songs("完整"), feed.data)
        repeat(2) {
            feed.refresh()
            finishReads()
            assertEquals(songs("完整").tracks, feed.data.tracks)
            assertFalse(feed.data.loading)
            assertNotNull(feed.data.error)
        }
        feed.refresh()
        finishReads()
        assertEquals(Results(page = 1), feed.data)
    }

    @Test fun logoutDiscardsALateResultAndTheQueuedSelection() = runBlocking {
        var valid = true
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        val feed = HomeRecommendations(this, { valid }) {
            calls++
            gate.await()
            songs("旧会话")
        }
        feed.observe(true, first)
        yield()
        feed.observe(true, second)
        valid = false
        gate.complete(Unit)
        finishReads()
        feed.observe(true, third)
        feed.refresh()
        feed.reconnect()
        finishReads()
        assertEquals(1, calls)
        assertEquals(Results(), feed.data)
        assertEquals(Results(), feed.dataFor(second))
    }

    @Test fun retiringTheViewModelStopsEvenANonCooperativeTransport() = runBlocking {
        val session = SupervisorJob()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val feed = HomeRecommendations(CoroutineScope(coroutineContext + session), { true }) {
            calls++
            withContext(NonCancellable) { gate.await() }
            songs("迟到")
        }
        feed.observe(true, first)
        yield()
        feed.observe(true, second)
        session.cancel()
        gate.complete(Unit)
        session.join()
        assertEquals(1, calls)
        assertEquals(Results(), feed.data)
    }
}
