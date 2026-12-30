package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.AccountPlaylist

class SongOrderTest {
    @Test fun railSelectionFollowsTheVisiblePageAndOnlyAvailableShortcuts() {
        val mine = RailProfileTarget.Mine
        val guest = RailLibrary(1, null, false, false, emptyList(), emptyList())
        val signed = guest.copy(signedIn = true)
        assertEquals("shelf:1", guest.activeKey(2, mine))
        assertEquals("music", signed.activeKey(2, mine))
        assertEquals("shelf:6", signed.copy(selected = 6).activeKey(2, mine))
        assertEquals("home", guest.activeKey(0, mine))
        assertNull(guest.activeKey(null, mine))
        assertEquals("settings", signed.activeKey(3, RailProfileTarget.Settings))
        assertEquals("account", signed.activeKey(3, RailProfileTarget.Account))
        val detail = signed.copy(selected = 2, activeSheet = "owner:sheet:USER:7")
        for (source in listOf(null, 0, 2, 3)) assertEquals(detail.activeSheet, detail.activeKey(source, mine))
    }

    @Test fun railShowsAllAccountPlaylistsKeepsTheLatestNameAndLimitsOnlyExtraSnapshots() {
        fun card(id: String, kind: String) =
            AccountPlaylist("1", id, "1", "public-$id", "当前$id", "", kind, false, true, true)
        val rows = (1..901).map { card("$it", if (it % 2 == 0) "collected" else "created") }
        val account = AccountMusic(rows + rows.first() + card("999", "favorite"), loaded = true)
        val snapshots = (listOf("USER:1", "USER:999") + (1..20).map { "PLAYLIST:$it" }).map {
            SavedSheet("here:sheet:$it", "旧名", "", 1)
        }
        val links = railLinks("here", snapshots, account)
        assertEquals(907, links.size)
        assertEquals("当前1", links.first().card.title)
        assertEquals("901", links[900].card.id)
        assertEquals(Kind.PLAYLIST, links[901].kind)
        assertEquals(links.size, links.distinctBy { it.navigationKey }.size)
        assertTrue(railLinks("other", snapshots, null).isEmpty())
        assertTrue(railLinks("here", emptyList(), account.copy(loaded = false)).isEmpty())
    }

    @Test fun railKeepsTheReadOnlyZeroIdAndDeduplicatesItsSnapshot() {
        val zero = AccountPlaylist("1", "0", "1", "", "只读", "", "created", false, false, false)
        val saved = listOf(SavedSheet("here:sheet:USER:0", "旧名", "", 1))
        val link = railLinks("here", saved, AccountMusic(listOf(zero), loaded = true)).single()
        assertEquals("只读", link.card.title)
        assertEquals("here:sheet:USER:0", link.key)
        assertFalse(safeId(link.card.id))
    }

    private val catalog = (1..1001).map { n ->
        if (n == 901) Track("restricted:1:$n", "受限项")
        else Track("kg:shared:1:2:entry:$n", "样本 $n", "甲", "合辑", fileId = n.toString(),
            artists = listOf(SongArtist("甲"), SongArtist(if (n % 100 == 0) "Beta" else "丙")))
    }

    @Test fun filteredOrderRetainsSourceNumbersAndDefaultQueueIndices() {
        val desc = SongOrder.Descending.arrange(catalog)
        val selected = desc.filter { it.value.matches(" beta ") }
        assertEquals((1000 downTo 100 step 100).toList(), selected.map { it.index + 1 })
        assertEquals("1000", selected.first().value.fileId)
        val queue = listStart(catalog, selected.first().value, true, false) as ListStart.Collection
        assertEquals(1000, queue.queue.size)
        assertEquals(998, queue.index)
        assertEquals("1000", queue.queue[queue.index].fileId)
        assertEquals("1", queue.queue.first().fileId)
        assertEquals("1001", queue.queue.last().fileId)
        assertEquals(catalog, SongOrder.Ascending.arrange(catalog).map { it.value })
        assertEquals(catalog, SongOrder.Original.arrange(catalog).map { it.value })
        assertEquals(901, desc.first { it.value.unavailable }.index + 1)
        assertEquals(catalog.indices.reversed().toList(), desc.map { it.index })
    }

    @Test fun everyDisplayOrderStartsTheOriginalQueueAtTheExactFilteredOccurrence() {
        for (order in SongOrder.entries) {
            val clicked = order.arrange(catalog).single { it.value.fileId == "1000" }.value
            val start = listStart(catalog, clicked, true, false) as ListStart.Collection
            assertEquals(998, start.index)
            assertSame(clicked, start.queue[start.index])
            assertEquals(catalog.filterNot { it.unavailable }, start.queue)
            assertEquals("1001", start.queue[start.index + 1].fileId)
            assertEquals(ListStart.Single(clicked, true), listStart(catalog, clicked, true, true))
            assertEquals(ListStart.Single(clicked, false), listStart(catalog, clicked, false, false))
        }
        assertEquals("1", catalog.first().fileId)
    }

    @Test fun searchesStructuredArtistsAndCombinedFieldsButNoPrivateIdentifiers() {
        val row = catalog[99].copy(uri = "content://hidden", cloudName = "private", fileId = "file-secret")
        assertTrue(row.matches("甲 beta"))
        assertTrue(row.matches("Beta 合辑"))
        assertTrue(row.matches("样本 100 甲"))
        assertTrue(row.matches(" "))
        for (query in listOf("hidden", "private", "file-secret", "shared")) assertFalse(row.matches(query))
    }

    @Test fun repeatedQueriesMatchDisplayCreditsWithMixedScriptsAndSpaces() {
        val row = catalog[99].copy(title = "样本 100", artist = "甲",
            artists = listOf(SongArtist("甲"), SongArtist("合唱Été"), SongArtist("嘉宾")))
        for (query in listOf("合唱", "100", "样本 100 甲", "甲 合唱", "合唱éTÉ", "ÉTÉ 嘉宾", " 嘉宾 合辑 ", "乙", "101", "甲 甲", "")) {
            val matches = CreditQuery(query)
            for (song in listOf(row, catalog[100], catalog[99], row)) {
                val displayed = listOf(song.title, song.artist) + song.artists.drop(1).map { it.name } + song.album
                val expected = displayed.joinToString(" ").contains(query.trim(), ignoreCase = true)
                assertEquals(query, expected, matches.matches(song))
            }
        }
    }

    @Test fun trailingVersionSurvivesEllipsisWithoutRewritingTheActualName() {
        val main = "合成标题".repeat(80)
        assertEquals(main to "(Live) 【第二版】", titleParts("$main (Live) 【第二版】"))
        assertEquals("示例" to "（甲（乙））", titleParts("示例（甲（乙））"))
        assertEquals("示例 (甲) 乙" to "[版本]", titleParts("示例 (甲) 乙[版本]"))
        for (name in listOf("", "(示例)", "示例 （", "样本 ()", "甲 [乙] 第三段", "示例（甲)")) {
            assertNull(titleParts(name))
        }
    }

    @Test fun locateUsesExactVisibleOccurrenceBeforeAnotherCopyOfTheRecording() {
        val rows = SongOrder.Descending.arrange(catalog).map { it.value }
        assertEquals(2, rows.currentOccurrence(catalog[998].copy()))
        assertEquals(-1, rows.currentOccurrence(null))
        assertEquals(-1, rows.currentOccurrence(catalog[900]))
        assertEquals(-1, rows.currentOccurrence(Track("cloud:99:1", "样本 100")))
        assertEquals(0, rows.currentOccurrence(Track("kg:shared:1:2", "样本")))
        val ambiguous = listOf(catalog[1].copy(title = "副本"), catalog[1])
        assertEquals(1, ambiguous.currentOccurrence(catalog[1]))
    }

    @Test fun favoritesShareOneBoundAccountOrderButNoOtherScopeOrPublicList() {
        val order = songOrderKey("alice", "alice:hearts", null)
        assertEquals("order:alice:hearts", order)
        assertEquals(order, songOrderKey("alice", "alice:sheet:USER:7", "7"))
        assertNotEquals(order, songOrderKey("alice", "alice:sheet:USER:7", null))
        assertNotEquals(order, songOrderKey("alice", "alice:sheet:PLAYLIST:7", "7"))
        assertNotEquals(order, songOrderKey("bob", "bob:sheet:USER:7", "7"))
    }

    @Test fun localLibraryOrderIsScopedWithoutInvalidatingTheExistingGuestPreference() {
        assertEquals("order:local", songOrderKey("guest", "local", null))
        assertEquals("order:alice:local", songOrderKey("alice", "local", "7"))
        assertNotEquals(songOrderKey("alice", "local", null), songOrderKey("bob", "local", null))
    }

    @Test fun dailyShortcutPinsEvenTodaysSnapshotAndDoesNotMatchTheLivePage() {
        val key = "guest:sheet:DAILY:2026-12-03"
        val daily = requireNotNull(SavedSheet(key, "日推", "", 1).link("guest"))
        assertEquals(key, daily.key)
        assertEquals("$key:offline", daily.navigationKey)
        assertEquals(sheetDestination(key, true), daily.navigationKey)
        assertNotEquals(sheetDestination(key, false), daily.navigationKey)
        val list = requireNotNull(SavedSheet("guest:sheet:PLAYLIST:7", "列表", "", 1).link("guest"))
        assertEquals(list.key, list.navigationKey)
    }

    @Test fun oldStoredValuesRestoreAndFailedWriteKeepsTheChoiceForRetry() = runBlocking {
        assertEquals(SongOrder.Title, SongOrdering(this, { 1 }, { true }).value)
        assertEquals(SongOrder.Artist, SongOrdering(this, { 2 }, { true }).value)
        val writes = mutableListOf<Int>()
        val order = SongOrdering(this, { throw ClassCastException() }) {
            writes.add(it)
            if (writes.size == 1) throw java.io.IOException()
            true
        }
        assertEquals(SongOrder.Original, order.value)
        assertNotNull(order.problem)
        order.choose(SongOrder.Descending)
        yield()
        assertNotNull(order.problem)
        assertEquals(SongOrder.Descending, order.value)
        order.choose(order.value)
        yield()
        assertNull(order.problem)
        assertEquals(listOf(4, 4), writes)
        assertNotNull(SongOrdering(this, { 12 }, { true }).problem)
    }

    @Test fun olderWriteCannotOvertakeANewerOrderOrShowALateFailure() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val commits = mutableListOf<Int>()
        val order = SongOrdering(this, { 0 }) { code ->
            commits += code
            if (code == 4) finish.await()
            code != 4
        }
        order.choose(SongOrder.Descending)
        yield()
        order.choose(SongOrder.Title)
        order.choose(SongOrder.Ascending)
        yield()
        assertEquals(listOf(4), commits)
        finish.complete(Unit)
        withTimeout(1000) { while (commits.size < 2) yield() }
        assertEquals(listOf(4, 3), commits)
        assertNull(order.problem)
        assertEquals(SongOrder.Ascending, order.value)
    }

    @Test fun railKeepsSourceAndPeriodAndRejectsUnknownOrForeignShelves() {
        fun saved(key: String) = SavedSheet(key, "示例", "", 1)
        fun card(id: String, kind: String) =
            AccountPlaylist("1", id, "1", "public-$id", "标题$id", "", kind, false, true, true)
        val saved = listOf("guest:sheet:USER:7", "guest:sheet:PLAYLIST:7", "other:sheet:USER:7",
            "guest:sheet:DAILY:2026-12-03", "guest:sheet:RANK:2@2026-12-01", "guest:sheet:USER:8",
            "guest:sheet:CLOUD:1", "guest:sheet:USER:7@8", "guest:sheet:UNKNOWN:1").map(::saved)
        val guest = railLinks("guest", saved, null)
        assertEquals(listOf(Kind.PLAYLIST, Kind.DAILY, Kind.RANK), guest.map { it.kind })
        assertEquals("2026-12-01", guest.last().period)
        assertEquals("guest:sheet:RANK:2@2026-12-01", guest.last().key)
        val account = AccountMusic(listOf(card("7", "created"), card("8", "favorite")), loaded = true)
        val links = railLinks("guest", saved, account)
        assertEquals(4, links.size)
        assertEquals(Kind.USER, links.first().kind)
        assertEquals(Kind.PLAYLIST, links[1].kind)
        assertEquals(6, railLinks("guest", (1..10).map { saved("guest:sheet:ALBUM:$it") }, null).size)
    }
}
