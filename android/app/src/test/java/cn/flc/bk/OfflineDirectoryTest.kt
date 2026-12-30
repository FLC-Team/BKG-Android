package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OfflineDirectoryTest {
    @Test fun pendingLocalReadIsDistinctFromMetadataOnlyAndMatchedSongs() {
        assertEquals("12 首 · 本机匹配待核对", offlineCounts(12, 0, null))
        assertEquals("12 首 · 仅列表", offlineCounts(12, 0, 0))
        assertEquals("匹配 3 / 12 首 · 本机匹配 2 首", offlineCounts(12, 3, 2))
    }

    private fun list(shelf: String, title: String = "合辑") = OfflineList(SavedSheet(shelf, title, "", 25L), 2)
    private val saved = listOf(
        list("a:sheet:RANK:88@2026-12-18", "星空"),
        list("a:sheet:ALBUM:4", "夜航"),
        list("a:sheet:PLAYLIST:7", "记录"),
        list("a:sheet:USER:7", "记录"),
        list("a:sheet:DAILY:2026-12-20"),
        list("a:sheet:UNKNOWN:42"), list("other:sheet:ALBUM:4"), list("a:sheet:CLOUD:3"),
        list("a:sheet:PLAYLIST:5@1"), list("a:sheet:DAILY:12@period")
    )
    private val rows = offlineLists("a", saved)
    private val songs = listOf(
        OfflineCredit("1", "启程", "主唱", "夏天", listOf(SongArtist("小羽", "35671"))),
        OfflineCredit("2", "返航", "金石", "冬季", emptyList())
    )

    @Test fun pinnedMatchesAreScopedToTheSameTextAndIndexAsOrdinaryLists() = runBlocking {
        val hash = "ab".repeat(16)
        val local = LocalIndexEntry("guest", "local:one", hash, "e".repeat(64), 100)
        val index = LocalCandidates(listOf(local))
        val one = Track("kg:$hash:2:3", "山海", audioId = "2", albumId = "3", hash = hash)
        val hearts = listOf(one, one.copy(id = "other", title = "夜航"), one.copy(id = "malformed", uri = "content://fake"))
        assertNull(findFavorite(emptyList(), "", index))
        assertNull(findFavorite(hearts, "缺少", index))
        assertEquals(OfflineFavorite(3, 0, "", 1), findFavorite(hearts, "我喜欢", index))
        assertEquals(OfflineFavorite(3, 1, "夜航", 0), findFavorite(hearts, "夜航", index))
        val favorite = findFavorite(hearts, "山海", index)
        assertEquals(OfflineFavorite(3, 2, "山海", 1), favorite)
        val results = listOf(rows[0].copy(local = 0), rows[1].copy(local = 1))
        val memo = OfflineMatches("山海", rows, results, index, hearts, favorite)
        val result = checkNotNull(memo.restore("山海", rows, index, hearts))
        val pending = OfflineResult(rows, favorite = favorite, counting = true)
        assertEquals(rows, pending.visible(false).hits)
        assertTrue(pending.visible(true).loading)
        assertTrue(pending.visible(true).hits.isEmpty())
        assertNull(pending.visible(true).favorite)
        assertEquals(listOf(results.last()), result.visible(true).hits)
        assertEquals(favorite, result.visible(true).favorite)
        assertNull(result.copy(favorite = favorite?.copy(local = 0)).visible(true).favorite)
        assertNull(memo.restore("山海", rows, LocalCandidates(emptyList()), hearts))
        assertNull(memo.restore("山海", rows, index, emptyList()))
        assertNull(memo.restore("山海", rows, index, hearts.drop(1)))
    }

    @Test fun nameAndPeriodHitsDoNotApplyANonSongFilterToTheOpenedList() = runBlocking {
        assertEquals(5, rows.size)
        assertEquals(5, findOffline("a", rows, " ") { _, _, _ -> error("read") }.size)
        assertTrue(findOffline("other", rows, "记录") { _, _, _ -> error("wrong account") }.isEmpty())
        val titles = findOffline("a", rows, "记录") { key, _, _ ->
            assertFalse(key.endsWith(":7"))
            songs
        }
        assertEquals(listOf(Kind.PLAYLIST, Kind.USER), titles.map { it.link.kind })
        assertTrue(titles.all { it.filter.isEmpty() && it.matches == 0 })
        val dates = findOffline("a", rows, "2026-12") { _, _, _ -> songs }
        assertEquals(listOf(Kind.RANK, Kind.DAILY), dates.map { it.link.kind })
        assertEquals("2026-12-18", dates.first().link.period)
    }

    @Test fun creditSearchAgreesWithTheSongTableAcrossPagedAndEmptyResults() = runBlocking {
        val calls = mutableListOf<String>()
        val found = findOffline("a", rows.take(1), " 小羽 夏天 ") { _, _, after ->
            calls += after
            listOf(if (after.isEmpty()) songs[0] else songs[1])
        }.single()
        assertEquals(listOf("", "1"), calls)
        assertEquals("小羽 夏天", found.filter)
        assertEquals(1, found.matches)
        assertTrue(findOffline("a", rows, "35671") { _, _, _ -> songs }.isEmpty())
        assertTrue(findOffline("a", rows, "absent") { _, _, _ -> songs }.isEmpty())
    }

    @Test fun onlyAReorderOfTheSameRevisionsRestoresACompletedSearch() {
        val filtered = rows.take(2).map { it.copy(matches = 1, filter = "合唱") }
        val search = OfflineMatches("合唱", rows, filtered)
        assertEquals(filtered.reversed(), search.restore("合唱", rows.reversed())?.hits)
        assertNull(search.restore("新歌", rows))
        assertNull(search.restore("合唱", rows.dropLast(1)))
        assertNull(search.restore("合唱", rows.map { it.copy(saved = it.saved + 1) }))
        assertNull(search.restore("合唱", rows.map { it.copy(link = it.link.copy(owner = "other")) }))
    }

    @Test fun missingAndRepeatingPagesNeverPublishPartialCounts() {
        for (bad in listOf(emptyList(), songs.take(1), songs + songs)) {
            assertThrows(SnapshotChanged::class.java) {
                runBlocking { findOffline("a", rows, "夏天") { _, _, _ -> bad } }
            }
        }
    }

    @Test fun cancelledQueryCannotDisplayStaleResultsOrReadAnotherList() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var reads = 0
        val old = async {
            findOffline("a", rows, "冬季") { _, _, _ ->
                reads++
                started.complete(Unit)
                withContext(NonCancellable) { finish.await() }
                songs
            }
        }
        started.await()
        old.cancel()
        finish.complete(Unit)
        old.join()
        assertTrue(old.isCancelled)
        assertEquals(1, reads)
        assertEquals(5, findOffline("a", rows, "夏天") { _, _, _ -> songs }.size)
    }
}
