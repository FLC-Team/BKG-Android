package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.CollectionInfo
import uniffi.bk_core.Track as ApiTrack

class DiscoveryTest {
    @Test fun hiddenChartRetriesOnceOnReturnAndRemembersSuccessfulEmptyResponse() = runBlocking {
        var reads = 0
        val browser = Discovery(this, { emptyList() }) { kind, _, number ->
            assertEquals(Kind.RANK, kind)
            if (++reads <= 2) error("offline")
            Results(page = number)
        }
        browser.chartVisibility(true)
        yield()
        assertNotNull(browser.charts.data.error)
        browser.chartVisibility(false)
        browser.chartVisibility(true)
        yield()
        assertEquals(1, reads)
        browser.chartVisibility(false)
        browser.reconnectCharts()
        yield()
        assertEquals(1, reads)
        browser.chartVisibility(true)
        browser.chartVisibility(true)
        yield()
        assertEquals(2, reads)
        browser.reconnectCharts()
        yield()
        browser.chartVisibility(false)
        browser.chartVisibility(true)
        yield()
        assertEquals(3, reads)
        assertNull(browser.charts.data.error)
        assertEquals(1, browser.charts.data.page)
    }

    private fun card(id: Int) = CollectionInfo(id.toString(), "示例 $id", "")
    private fun batch(page: Int, vararg values: Int) =
        Results(cards = values.map(::card), total = 4, page = page)

    @Test fun largePlaylistRetainsShieldedPositionButNeverQueuesOrExportsIt() {
        val blocked = ApiTrack("", "", "", "", "", "", "", 0L, -1, "177", unavailable = true)
        val marker = blocked.publicRow("g_14")
        assertTrue(marker.unavailable)
        assertNull(marker.shareText())
        assertFalse(marker.canOpenCatalogue())
        assertThrows(IllegalStateException::class.java) { marker.toApi() }
        assertThrows(IllegalStateException::class.java) { blocked.toSong() }
        assertThrows(IllegalStateException::class.java) { blocked.copy(fileId = "0").publicRow("g_14") }
        assertThrows(IllegalStateException::class.java) { blocked.publicRow("-1") }
        assertNotEquals(marker, blocked.publicRow("g_15"))
        val normal = ApiTrack("a".repeat(32), "12", "25", "占位测试", "", "", "", 100L, 1)
        val rows = (1..952).map {
            if (it == 177) marker else normal.copy(fileId = it.toString()).publicRow("g_14")
        }
        var full = Results()
        rows.chunked(50).forEachIndexed { i, tracks ->
            full = full.plusPage(Results(tracks, total = 952, page = i + 1))
        }
        assertFalse(full.more)
        assertEquals(952, full.count)
        assertEquals(marker, full.tracks[176])
        val queue = full.tracks.playableRows()
        assertEquals(951, queue.size)
        assertEquals("178", queue[176].fileId)
        assertEquals(1, queue.map { it.recordingId }.distinct().size)
    }

    @Test fun discoveriesUseReceivedRowsButSnapshotCompletionRequiresEveryTrack() {
        val source = batch(1, 1, 2).copy(received = 3)
        val first = Results().plusPage(source, browse = true)
        assertTrue(first.more)
        val last = first.plusPage(batch(2, 3).copy(estimated = true, total = 5), browse = true)
        assertEquals(4, last.total)
        assertEquals(4, last.received)
        assertEquals(3, last.count)
        assertFalse(last.estimated || last.more)
        assertThrows(IllegalStateException::class.java) { first.plusPage(batch(2, 1, 2), browse = true) }
        val tracks = (1..4).map { Track("kg:$it", "歌 $it") }
        val sheet = Results(tracks.take(2), page = 1, total = 4)
        val partial = sheet.plusPage(Results(tracks.subList(1, 3), page = 2, total = 3, estimated = true))
        assertEquals(4, partial.total)
        assertEquals(3, partial.received)
        assertTrue(partial.more)
        assertThrows(IllegalStateException::class.java) {
            partial.plusPage(Results(page = 3, estimated = true, total = 3))
        }
        assertFalse(partial.plusPage(Results(tracks.takeLast(1), page = 3, estimated = true, total = 5)).more)
    }

    @Test fun oversizedRecommendationsNeedAnotherProbeEvenIfTheEstimateLags() {
        fun oversized(n: Int) = Results(cards = List(35) { card(n * 35 + it) }, page = n,
            total = (n - 1) * 30 + 36, estimated = true)
        val second = Results().plusPage(oversized(1), true).plusPage(oversized(2), true)
        assertThrows(IllegalStateException::class.java) {
            Results().plusPage(oversized(1), requested = 30)
        }
        assertEquals(70, second.received)
        assertTrue(second.more)
        val end = second.plusPage(Results(page = 3, total = 60, estimated = true), true)
        assertFalse(end.more)
        assertEquals(70, end.total)
    }

    @Test fun reselectingAPlaylistCategoryKeepsBothLoadedPagesAndItsLocation() = runBlocking {
        val calls = mutableListOf<String>()
        val discovery = Discovery(this, { listOf(card(4), card(5), card(4)) }) { kind, tag, n ->
            calls += "$kind.$tag.$n"
            if (n == 1) batch(1, 1, 2) else batch(2, 3, 4)
        }
        discovery.select(Kind.PLAYLIST)
        yield()
        assertEquals(listOf("0", "4", "5"), discovery.tags.map { it.id })
        discovery.select(Kind.PLAYLIST, "4")
        yield()
        val first = discovery.current
        first.moreOrRetry()
        first.moreOrRetry()
        yield()
        first.index = 2
        first.offset = 21
        discovery.select(Kind.PLAYLIST, "5")
        yield()
        discovery.select(Kind.ALBUM)
        yield()
        discovery.select(Kind.PLAYLIST)
        assertEquals("5", discovery.current.tag)
        discovery.select(Kind.PLAYLIST, "4")
        discovery.select(Kind.PLAYLIST, "private")
        yield()
        assertSame(first, discovery.current)
        assertEquals(4, first.data.count)
        assertEquals(2, first.index)
        assertEquals(21, first.offset)
        assertEquals(listOf("PLAYLIST.0.1", "PLAYLIST.4.1", "PLAYLIST.4.2", "PLAYLIST.5.1", "ALBUM.chn.1"), calls)
    }

    @Test fun albumsRetainIndependentPagesAndLocationsAcrossRegionsAndSections() = runBlocking {
        val calls = mutableListOf<String>()
        val discovery = Discovery(this, { error("Unexpected playlist tags") }) { kind, region, page ->
            if (kind != Kind.ALBUM) Results(page = page) else {
                calls += "$region.$page"
                val start = AlbumRegion.entries.first { it.code == region }.ordinal * 100 + (page - 1) * 2
                batch(page, start + 1, start + 2)
            }
        }
        discovery.select(Kind.ALBUM)
        assertEquals("chn", discovery.current.tag)
        val saved = mutableListOf<DiscoveryPage>()
        for ((index, code) in listOf("chn", "eur", "jpn", "kor").withIndex()) {
            discovery.select(Kind.ALBUM, code)
            yield()
            val page = discovery.current
            assertEquals(code, page.tag)
            assertEquals(2, page.data.count)
            page.moreOrRetry()
            page.moreOrRetry()
            yield()
            page.index = index
            page.offset = 20 + index
            page.headerVisible = index == 0
            saved += page
        }
        discovery.select(Kind.SONG)
        yield()
        discovery.select(Kind.ALBUM)
        assertSame(saved.last(), discovery.current)
        for (invalid in listOf("", "0", "en", "CHN", "chn,eur")) discovery.select(Kind.ALBUM, invalid)
        assertSame(saved.last(), discovery.current)
        saved.forEachIndexed { index, page ->
            discovery.select(Kind.ALBUM, page.tag)
            assertSame(page, discovery.current)
            assertEquals(index, page.index)
            assertEquals(20 + index, page.offset)
            assertEquals(index == 0, page.headerVisible)
            assertEquals(2, page.data.page)
            assertFalse(page.data.more)
            assertEquals((1..4).map { card(index * 100 + it) }, page.data.cards)
        }
        assertEquals(listOf("chn.1", "chn.2", "eur.1", "eur.2", "jpn.1", "jpn.2", "kor.1", "kor.2"), calls)
    }

    @Test fun emptyAndMissingRegionsDoNotBorrowTheChineseListOrEachOthersRetry() = runBlocking {
        val calls = mutableListOf<String>()
        val discovery = Discovery(this, { emptyList() }) { _, region, page ->
            calls += region
            when (region) {
                "chn" -> batch(page, 1, 2)
                "jpn" -> Results(page = page, estimated = true)
                "kor" -> if (calls.count { it == region } == 1) error("地区数据缺失") else batch(page, 7, 8)
                else -> error("Unexpected region")
            }
        }
        discovery.select(Kind.ALBUM)
        yield()
        discovery.select(Kind.ALBUM, "jpn")
        yield()
        val empty = discovery.current
        assertTrue(empty.data.cards.isEmpty())
        assertNull(empty.data.error)
        assertEquals(1, empty.data.page)
        assertFalse(empty.data.more)
        discovery.select(Kind.ALBUM, "kor")
        yield()
        val failed = discovery.current
        assertEquals("地区数据缺失", failed.data.error)
        assertTrue(failed.data.cards.isEmpty())
        discovery.select(Kind.ALBUM, "jpn")
        discovery.select(Kind.ALBUM, "kor")
        failed.moreOrRetry()
        yield()
        assertNull(failed.data.error)
        assertEquals(listOf(card(7), card(8)), failed.data.cards)
        assertTrue(empty.data.cards.isEmpty())
        assertEquals(listOf("chn", "jpn", "kor", "kor"), calls)
    }

    @Test fun staleRegionReplyCannotReplaceTheRetriedPageAfterSwitchingBack() = runBlocking {
        val release = CompletableDeferred<Unit>()
        var chinese = 0
        val discovery = Discovery(this, { emptyList() }) { _, region, page ->
            if (region == "eur") batch(page, 7, 8) else if (++chinese == 1) {
                // Simulate an already running native request that outlives cancellation.
                withContext(NonCancellable) { release.await() }
                batch(page, 99)
            } else batch(page, 1, 2)
        }
        try {
            discovery.select(Kind.ALBUM)
            yield()
            assertTrue(discovery.current.data.loading)
            discovery.select(Kind.ALBUM, "eur")
            yield()
            discovery.select(Kind.ALBUM, "chn")
            yield()
        } finally {
            release.complete(Unit)
        }
        yield()
        assertEquals(2, chinese)
        assertFalse(discovery.current.data.loading)
        assertEquals(listOf(card(1), card(2)), discovery.current.data.cards)
        discovery.select(Kind.ALBUM, "eur")
        assertEquals(listOf(card(7), card(8)), discovery.current.data.cards)
    }

    @Test fun retryTargetsTheFailedRegionAndPageWhenAnotherRegionHasLoaded() = runBlocking {
        val calls = mutableListOf<String>()
        val discovery = Discovery(this, { emptyList() }) { _, region, page ->
            calls += "$region.$page"
            when {
                region == "chn" -> batch(page, 8, 9)
                calls.size == 2 || calls.size == 5 -> error("离线")
                page == 1 -> batch(page, 1, 2)
                else -> batch(page, 3, 4)
            }
        }
        discovery.select(Kind.ALBUM, "jpn")
        yield()
        val japan = discovery.current
        japan.moreOrRetry()
        yield()
        assertEquals("离线", japan.data.error)
        assertEquals(listOf(card(1), card(2)), japan.data.cards)
        discovery.select(Kind.ALBUM, "chn")
        yield()
        val china = discovery.current
        discovery.select(Kind.ALBUM, "jpn")
        discovery.current.moreOrRetry()
        yield()
        assertEquals(4, japan.data.count)
        discovery.refresh()
        yield()
        assertEquals("离线", japan.data.error)
        assertEquals(4, japan.data.count)
        discovery.select(Kind.ALBUM, "chn")
        discovery.select(Kind.ALBUM, "jpn")
        discovery.current.moreOrRetry()
        yield()
        assertEquals(listOf("jpn.1", "jpn.2", "chn.1", "jpn.2", "jpn.1", "jpn.1"), calls)
        assertEquals(listOf(card(8), card(9)), china.data.cards)
        assertEquals(listOf(card(1), card(2)), japan.data.cards)
        assertNull(japan.data.error)
    }

    @Test fun regionContinuationCanExtendAShortPageOrEndAFullPage() = runBlocking {
        val page = DiscoveryPage(Kind.ALBUM, "eur", this) { _, _, n ->
            when (n) {
                // One invalid ID was removed from the two source rows. has_more is true.
                1 -> Results(cards = listOf(card(1)), page = 1, received = 2, total = 3, estimated = true)
                // The endpoint offset is 30, while only two rows have actually been received.
                2 -> Results(cards = (2..31).map(::card), page = 2, total = 60, estimated = true)
                else -> error("Unexpected page")
            }
        }
        page.load()
        yield()
        assertTrue(page.data.more)
        page.moreOrRetry()
        yield()
        assertEquals(32, page.data.received)
        assertEquals(31, page.data.count)
        assertFalse(page.data.more)
    }

    @Test fun retryReturningTerminalEmptyPageClearsTheAppendError() = runBlocking {
        var failed = false
        val page = DiscoveryPage(Kind.ALBUM, "kor", this) { _, _, n ->
            if (n == 1) Results(cards = (1..30).map(::card), page = 1, total = 31, estimated = true)
            else if (!failed) {
                failed = true
                error("暂时离线")
            } else Results(page = 2, total = 30, estimated = true)
        }
        page.load()
        yield()
        page.moreOrRetry()
        yield()
        assertNotNull(page.data.error)
        page.moreOrRetry()
        yield()
        assertNull(page.data.error)
        assertFalse(page.data.more)
        assertEquals(30, page.data.count)
    }

    @Test fun failedRefreshAndFailedAppendRetryDifferentPages() = runBlocking {
        val calls = mutableListOf<Int>()
        val page = DiscoveryPage(Kind.ALBUM, "chn", this) { _, _, n ->
            calls += n
            if (calls.size == 2 || calls.size == 4) error("离线")
            if (n == 1) batch(n, 1, 2) else batch(n, 3, 4)
        }
        page.load()
        yield()
        page.moreOrRetry()
        yield()
        assertEquals(2, page.data.count)
        assertEquals("离线", page.data.error)
        page.moreOrRetry()
        yield()
        assertEquals(4, page.data.count)
        page.load()
        yield()
        assertEquals(4, page.data.count)
        page.moreOrRetry()
        yield()
        assertEquals(listOf(1, 2, 2, 1, 1), calls)
        assertNull(page.data.error)
    }

    @Test fun lateListCannotReplaceANewSelectionEvenOnRoundTrip() = runBlocking {
        var calls = 0
        val discovery = Discovery(this, { error("目录不可用") }) { kind, _, _ ->
            if (kind == Kind.PLAYLIST && ++calls == 1) {
                try { awaitCancellation() } catch (_: CancellationException) { batch(1, 99) }
            } else batch(1, 3, 4)
        }
        discovery.select(Kind.PLAYLIST)
        yield()
        assertTrue(discovery.tagError)
        discovery.select(Kind.SONG)
        discovery.select(Kind.PLAYLIST)
        yield()
        assertEquals(listOf(card(3), card(4)), discovery.current.data.cards)
        assertFalse(discovery.current.data.loading)
    }

    @Test fun gridsFollowAvailablePaneWidthAndLargeText() {
        assertEquals(2, discoveryColumns(Kind.PLAYLIST, 300, 1f))
        assertEquals(3, discoveryColumns(Kind.ALBUM, 480, 1f))
        assertEquals(2, discoveryColumns(Kind.ALBUM, 480, 1.7f))
        assertEquals(1, discoveryColumns(Kind.RANK, 588, 1f))
        assertEquals(2, discoveryColumns(Kind.SONG, 830, 1f))
        assertEquals(6, discoveryColumns(Kind.PLAYLIST, 1210, 1f))
    }
}
