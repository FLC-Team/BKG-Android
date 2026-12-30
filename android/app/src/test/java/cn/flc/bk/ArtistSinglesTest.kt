package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.ApiException

class ArtistSinglesTest {
    private fun sample(n: Int) = Track("kg::$n:8", "同名样本", "甲", "样本集", albumId = "8",
        audioId = n.toString(), artists = listOf(SongArtist("甲", "52")))

    private fun batch(page: Int, total: Int, vararg ids: Int) =
        Results(ids.map(::sample), total = total, page = page)

    @Test fun observingTheLastTwoSongsNeedsTheCurrentLayoutAndAConfirmedUnfailedPage() = runBlocking {
        val list = ArtistSingles()
        assertNull(list.tailPage(0, 3, 2))
        list.load(this, false, { true }) { batch(it, 8, 1, 2, 3, 4) }
        yield()
        assertNull(list.tailPage(0, 7, 3))
        for (index in 4..6) assertEquals(1, list.tailPage(0, 7, index))
        list.load(this, true, { true }) { error("单曲续页失败") }
        assertNull(list.tailPage(0, 7, 6))
        yield()
        assertTrue(list.nextAppend)
        assertNull(list.tailPage(0, 7, 6))
        list.load(this, list.nextAppend, { true }) { batch(it, 8, 4, 5) }
        yield()
        assertEquals(5, list.data.count)
        assertEquals(6, list.data.received)
        assertNull("An old footer must not trigger another page", list.tailPage(0, 7, 6))
        assertEquals(2, list.tailPage(0, 8, 5))
        list.load(this, false, { true }) { batch(it, 6, 1, 2, 3, 4, 5) }
        yield()
        assertNull("A refresh replaces the list even at equal size", list.tailPage(0, 8, 6))
        assertEquals(1, list.tailPage(1, 8, 6))
        list.load(this, true, { true }) { batch(it, 6, 6) }
        yield()
        assertNull(list.tailPage(1, 9, 8))
    }

    @Test fun releaseOrderUsesRawProgressAndKeepsConfirmedTotalAcrossEstimatedPages() = runBlocking {
        val list = ArtistSingles()
        val calls = mutableListOf<Int>()
        fun load() = list.load(this, list.nextAppend, { true }) { page ->
            calls.add(page)
            when (page) {
                1 -> batch(1, 5, 8, 6)
                2 -> batch(2, 32, 6, 7).copy(estimated = true)
                else -> batch(3, 5, 2)
            }
        }
        assertTrue(list.initial)
        load()
        load()
        yield()
        load()
        yield()
        assertEquals(5, list.data.total)
        assertFalse(list.data.estimated)
        assertTrue(list.data.more)
        assertEquals(4, list.data.received)
        load()
        yield()
        assertEquals(listOf(1, 2, 3), calls)
        assertEquals(listOf(8, 6, 7, 2).map(::sample), list.data.tracks)
        assertFalse(list.data.more)
        assertFalse(list.data.fromSnapshot)
        list.load(this, true, { true }) { error("must not append after final page") }
        yield()
        assertNull(list.data.error)
    }

    @Test fun retryKeepsTheRightPageAndResetsPositionOnlyAfterSuccessfulRefresh() = runBlocking {
        val list = ArtistSingles()
        val calls = mutableListOf<Int>()
        fun request(append: Boolean, reply: (Int) -> Results) {
            list.load(this, append, { true }) { calls += it; reply(it) }
        }
        request(false) { batch(it, 4, 1, 2) }
        yield()
        list.index = 2
        list.offset = 9
        request(true) { batch(it, 4, 1, 2) }
        yield()
        assertTrue(list.nextAppend)
        assertFalse(list.headerFeedback)
        assertNotNull(list.data.error)
        assertEquals(1, list.data.page)
        request(list.nextAppend) { batch(it, 4, 3) }
        yield()
        val visible = list.data
        request(false) { error("合成失败") }
        assertTrue(list.headerFeedback)
        yield()
        assertEquals(visible, list.data.copy(error = null))
        assertTrue(list.headerFeedback)
        assertFalse(list.nextAppend)
        assertEquals(2, list.index)
        assertEquals(9, list.offset)
        request(list.nextAppend) { batch(it, 1, 8) }
        yield()
        assertEquals(listOf(1, 2, 2, 1, 1), calls)
        assertEquals(listOf(sample(8)), list.data.tracks)
        assertFalse(list.headerFeedback)
        assertEquals(1, list.revision)
        assertEquals(0, list.index)
        assertEquals(0, list.offset)
    }

    @Test fun emptyProbeClearsRetryButKnownMissingOrPrivateRowsCannotReplaceAValidPage() = runBlocking {
        val list = ArtistSingles()
        val full = (1..DISCOVERY_PAGE_SIZE).map(::sample)
        list.load(this, false, { true }) { Results(full, page = it, total = full.size + 1, estimated = true) }
        yield()
        assertTrue(list.data.more)
        list.load(this, true, { true }) { error("合成断网") }
        yield()
        list.load(this, list.nextAppend, { true }) { Results(page = it, total = full.size, estimated = true) }
        yield()
        assertNull(list.data.error)
        assertFalse(list.data.more)
        assertEquals(full, list.data.tracks)
        list.load(this, false, { true }) { batch(it, 2, 1) }
        yield()
        for (invalid in listOf(
            Results(page = 2, total = 2),
            batch(3, 2, 2),
            Results(full + sample(70), total = 32, page = 2),
            Results(listOf(sample(2).copy(uri = "content://media/external/audio/media/1")), total = 2, page = 2),
            Results(listOf(sample(2).copy(id = "kg:abc:2:8", hash = "abc")), total = 2, page = 2),
            Results(listOf(sample(2).copy(audioId = "3")), total = 2, page = 2),
            Results(listOf(sample(2).copy(cloudAudioId = "9")), total = 2, page = 2)
        )) {
            list.load(this, true, { true }) { invalid }
            yield()
            assertNotNull(list.data.error)
            assertEquals(1, list.data.page)
            assertEquals(listOf(sample(1)), list.data.tracks)
        }
    }

    @Test fun cancelledNativeResponseCannotOverwriteReopenedTabAndSessionChangesDiscardResults() = runBlocking {
        val list = ArtistSingles()
        var active = true
        val late = CompletableDeferred<Results>()
        list.load(this, false, { active }) { withContext(NonCancellable) { late.await() } }
        yield()
        list.cancel()
        assertTrue(list.initial)
        list.load(this, false, { active }) { batch(1, 1, 8) }
        yield()
        late.complete(batch(1, 1, 9))
        yield()
        val expected = batch(1, 1, 8)
        assertEquals(expected, list.data)
        list.load(this, false, { active }) { active = false; batch(1, 1, 7) }
        yield()
        assertEquals(expected, list.data)
        list.load(this, false, { active }) { fail("inactive session"); Results() }
        yield()
        assertEquals(expected, list.data)
    }

    @Test fun reconnectResumesTheFailedAppendIndependentlyOfPopularTracksOnlyOnce() = runBlocking {
        val list = ArtistSingles()
        val calls = mutableListOf<Int>()
        val resumed = mutableListOf<VisibleRead>()
        lateinit var reads: ReconnectReads
        fun load() = list.load(this, list.nextAppend, { true }, reads) { page ->
            calls += page
            batch(page, 2, page)
        }
        reads = ReconnectReads(this, { true }) { key ->
            resumed += key
            if (key == VisibleRead.SINGLES && list.needsRetry(list, reads)) load()
        }
        reads.observe(true)
        load()
        yield()
        reads.observe(false)
        runCatching { reads.read(VisibleRead.TRACKS) { fail("offline popular read") } }
        load()
        yield()
        assertNotNull(list.data.error)
        assertTrue(list.nextAppend)
        assertEquals(listOf(sample(1)), list.data.tracks)
        assertFalse(list.needsRetry(list, reads))
        reads.observe(true)
        reads.observe(true)
        coroutineContext.job.children.toList().joinAll()
        yield()
        assertEquals(setOf(VisibleRead.SINGLES, VisibleRead.TRACKS), resumed.toSet())
        assertEquals(2, resumed.size)
        assertEquals(listOf(1, 2), calls)
        assertEquals(listOf(sample(1), sample(2)), list.data.tracks)
        assertFalse(list.needsRetry(list, reads))
        assertNull(list.data.error)
    }

    @Test fun hiddenArtistRetainsRefreshAcrossNavigationButNeverLendsItToAnotherPaneOrLogin() = runBlocking {
        val parent = ArtistSingles()
        val other = ArtistSingles()
        var current = true
        val reads = ReconnectReads(this, { current }) { fail("hidden page was closed") }
        reads.observe(true)
        parent.load(this, false, { current }, reads) { batch(it, 3, 1) }
        yield()
        parent.load(this, false, { current }, reads) { throw IllegalStateException("超时", ApiException.Timeout()) }
        yield()
        assertFalse(parent.nextAppend)
        assertEquals(listOf(sample(1)), parent.data.tracks)
        // A rotation by itself does not warrant a retry.
        reads.stop()
        reads.observe(true)
        assertFalse(parent.needsRetry(parent, reads))
        parent.cancel()
        reads.forget(VisibleRead.SINGLES)
        reads.observe(false)
        reads.observe(true)
        assertFalse(parent.needsRetry(null, reads))
        assertFalse(parent.needsRetry(other, reads))
        assertFalse(other.needsRetry(other, reads))
        assertTrue(parent.needsRetry(parent, reads))
        val replacement = ReconnectReads(this, { true }) { fail() }
        replacement.observe(false)
        replacement.observe(true)
        assertFalse(parent.needsRetry(parent, replacement))
        current = false
        assertFalse(parent.needsRetry(parent, reads))
        current = true
        parent.load(this, parent.nextAppend, { current }, reads) { page ->
            assertEquals(1, page)
            batch(page, 1, 8)
        }
        assertFalse(parent.needsRetry(parent, reads))
        yield()
        assertEquals(listOf(sample(8)), parent.data.tracks)
        assertFalse(parent.needsRetry(parent, reads))
    }

    @Test fun lateNetworkFailureWaitsForUncoveredPaneAndLaterServiceErrorsDoNotReplay() = runBlocking {
        val list = ArtistSingles()
        val resumed = mutableListOf<VisibleRead>()
        val reads = ReconnectReads(this, { true }) { resumed += it }
        reads.observe(true)
        list.load(this, false, { true }, reads) {
            reads.observe(false)
            reads.observe(true)
            throw IllegalStateException("断网", ApiException.Network())
        }
        yield()
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(VisibleRead.SINGLES), resumed)
        assertFalse(list.needsRetry(null, reads))
        reads.stop()
        assertFalse(list.needsRetry(list, reads))
        reads.observe(true)
        assertTrue(list.needsRetry(list, reads))
        for (cause in listOf(ApiException.RateLimited(), ApiException.Denied(), ApiException.InvalidResponse())) {
            list.load(this, false, { true }, reads) { throw IllegalStateException("服务端错误", cause) }
            yield()
            assertNotNull(list.data.error)
            reads.observe(false)
            reads.observe(true)
            assertFalse(list.needsRetry(list, reads))
        }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(VisibleRead.SINGLES), resumed)
    }

    @Test fun onlyVerifiedSingleCreditsAndAlbumsLinkDirectly() {
        val song = sample(42)
        val links = checkNotNull(song.catalogLinks())
        assertEquals("52", links.artist?.id)
        assertEquals("8", links.album?.id)
        val duet = song.copy(artists = song.artists + SongArtist("甲", "54"))
        assertNull(duet.catalogLinks()?.artist)
        assertNotNull(duet.catalogLinks()?.artistLabel)
        assertNull(song.copy(artists = emptyList()).catalogLinks()?.artist)
        assertNull(song.copy(artists = listOf(SongArtist("甲", "007"))).catalogLinks()?.artist)
        assertNull(song.copy(artists = listOf(SongArtist("content://fixture", "12"))).catalogLinks()?.artistLabel)
        assertNull(song.copy(albumId = "0", id = "kg::42:0").catalogLinks()?.album)
        assertNull(song.copy(albumId = "20").catalogLinks())
        assertNull(song.copy(cloudName = "云盘样本").catalogLinks())
        assertNull(song.copy(uri = "content://media/external/audio/media/1").catalogLinks())
        assertNull(song.copy(id = "restricted:sample:1").catalogLinks())
    }
}
