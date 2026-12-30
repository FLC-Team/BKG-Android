package cn.flc.bk

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import uniffi.bk_core.CollectionInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SnapshotRoomTest {
    private val first = Track("kg:first:1:8", "合成条目")
    private val second = Track("kg:second:2:8", "另一条目")

    private fun isolated(block: suspend Library.() -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            db.library().block()
        } finally {
            db.close()
        }
    }

    @Test fun clearedPublicSheetRetainsItsHeaderAndRejectsUnprovenOrInterruptedReplacement() = isolated {
        withTimeout(5000) { Catalog.active.filterNotNull().first() }
        val sheet = Sheet(Kind.PLAYLIST, CollectionInfo("g_7", "测试歌单", ""))
        val missing = readSheet(sheet.key).toResults(Kind.PLAYLIST, loading = true)
        assertFalse(missing.fromSnapshot)
        assertFalse(missing.hasRowsOrKnownEmpty)
        snapshot(sheet, listOf(first, second))
        val old = savedAt(sheet.key)!!
        snapshot(sheet, emptyList())
        snapshot(sheet, emptyList(), "other")
        var checks = 0
        expectConflict { snapshot(sheet, emptyList(), "g_7") { ++checks == 1 } }
        assertEquals(old, savedAt(sheet.key))
        assertEquals(listOf(first, second), readSheet(sheet.key).tracks)
        snapshot(sheet, emptyList(), "g_7")
        val stored = readSheet(sheet.key).toResults(Kind.PLAYLIST, loading = false)
        assertTrue(stored.fromSnapshot)
        assertTrue(stored.hasRowsOrKnownEmpty)
        assertNull(stored.emptyPlaylistId)
        assertTrue(stored.tracks.isEmpty())
        assertTrue(savedAt(sheet.key)!! > old)
        assertEquals(0, offlineRows(sheet.owner).first().single().entries)
        val preview = snapshotSummaries(sheet.owner, emptyList())
        assertEquals(0, preview.single().entries)
        removeSnapshots(sheet.owner, preview, emptyList()) { true }
        assertFalse(readSheet(sheet.key).hasHeader)
    }

    @Test fun overlappingOrMissingOccurrenceIdsCannotSilentlyShrinkAnExistingSnapshot() = isolated {
        withTimeout(5000) { Catalog.active.filterNotNull().first() }
        val sheet = Sheet(Kind.PLAYLIST, CollectionInfo("g_7", "测试歌单", ""))
        val pinned = "alpha:hearts"
        val original = listOf(first, second)
        snapshot(sheet, original)
        saveAccountSheet("alpha", "7", "我喜欢", "", true, original)
        val before = savedAt(sheet.key)
        for (invalid in listOf(listOf(first, first.copy(title = "另一条")), listOf(second.copy(id = "")))) {
            assertTrue(runCatching { snapshot(sheet, invalid) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { saveAccountSheet("alpha", "7", "我喜欢", "", true, invalid) }
                .exceptionOrNull() is IllegalStateException)
            assertEquals(before, savedAt(sheet.key))
            assertEquals(original, shelf(sheet.key).first())
            assertEquals(original, shelf(pinned).first())
        }
    }

    @Test fun explicitShieldMarkerDoesNotOverwriteTheLastCompleteShelf() = isolated {
        withTimeout(5000) { Catalog.active.filterNotNull().first() }
        val sheet = Sheet(Kind.PLAYLIST, CollectionInfo("g_7", "测试歌单", ""))
        snapshot(sheet, listOf(first, second))
        val before = savedAt(sheet.key)
        snapshot(sheet, listOf(second, Track("restricted:g_7:5", "不可用")))
        assertEquals(before, savedAt(sheet.key))
        assertEquals(listOf(first, second), shelf(sheet.key).first())
    }

    @Test fun publicAndAccountPublicationSurviveClockRollbackAndUseInsertionOrder() = isolated {
        val owner = withTimeout(5000) { Catalog.active.filterNotNull().first() }.owner
        val future = System.currentTimeMillis() + 86_400_000L
        val previous = (1..10).map { i ->
            val key = "$owner:sheet:ALBUM:$i"
            saveSheet(SavedSheet(key, "先前列表", "", future + i))
            save(listOf(Entry(key, future + i, first)))
            key
        }
        val current = Sheet(Kind.PLAYLIST, CollectionInfo("g_7", "新列表", ""))
        snapshot(current, listOf(second))
        assertEquals(listOf(current.key) + previous.drop(1).reversed(), sheets(owner))
        assertNull(savedAt(previous.first()))
        assertTrue(shelf(previous.first()).first().isEmpty())
        assertEquals(listOf(second), shelf(current.key).first())

        val accountKey = "$owner:sheet:USER:11"
        saveAccountSheet(owner, "11", "账号列表", "", false, listOf(first))
        val expected = listOf(accountKey, current.key) + previous.drop(2).reversed()
        assertEquals(expected, sheets(owner))
        assertEquals(expected, savedSheets(owner).first().map { it.shelf })
        assertEquals(expected, snapshotSummaries(owner, emptyList()).map { it.shelf })
        assertEquals(listOf(first), shelf(accountKey).first())
        // A refresh of the oldest remaining entry moves it to the front without another eviction.
        val replacement = Sheet(Kind.ALBUM, CollectionInfo("3", "刷新", ""))
        snapshot(replacement, listOf(second))
        assertEquals(listOf(replacement.key) + expected.dropLast(1), sheets(owner))
        assertEquals(listOf(second), shelf(replacement.key).first())
    }

    @Test fun offlineVisitProtectsAnOlderListWithoutChangingItsRevisionOrOpeningAnotherAccount() = isolated {
        for (id in 1..10) saveAccountSheet("a_b", id.toString(), "歌单 $id", "", false, listOf(first))
        saveAccountSheet("axb", "1", "另一账号", "", false, listOf(second))
        val key = "a_b:sheet:USER:1"
        val previous = savedAt(key)
        assertEquals(0, visitSnapshot("axb", key))
        assertEquals(0, visitSnapshot("a_b", "axb:sheet:USER:1"))
        assertEquals(1, visitSnapshot("a_b", key))
        assertEquals(0, visitSnapshot("a_b", key))
        assertEquals(previous, savedAt(key))
        saveAccountSheet("a_b", "11", "新列表", "", false, listOf(second))
        val lists = offlineDirectory("a_b").first()
        assertEquals(10, lists.size)
        assertEquals(key, lists[1].saved.shelf)
        assertEquals(1, lists[1].entries)
        assertEquals(listOf(first), shelf(key).first())
        assertNull(savedAt("a_b:sheet:USER:2"))
        assertEquals(0, visitSnapshot("a_b", "a_b:sheet:USER:2"))
        assertEquals(listOf(second), shelf("axb:sheet:USER:1").first())
    }

    @Test fun readBackUpdatesOnlyExistingCopiesInPlaceAndRollsBackOnSessionChange() = isolated {
        saveAccountSheet("alpha", "1", "原有", "", false, listOf(first))
        saveAccountSheet("alpha", "2", "较近", "", false, listOf(second))
        val before = snapshotSummaries("alpha", emptyList())
        val key = before.last().shelf
        saveAccountSheet("alpha", "3", "未访问", "", false, listOf(second), visited = false)
        assertEquals(before, snapshotSummaries("alpha", emptyList()))
        saveAccountSheet("alpha", "1", "编辑后", "", false, emptyList(), visited = false)
        val after = snapshotSummaries("alpha", emptyList())
        assertEquals(before.map { it.shelf }, after.map { it.shelf })
        assertEquals("编辑后", after.last().title)
        assertEquals(0, after.last().entries)
        assertTrue(after.last().added > before.last().added)
        var checks = 0
        try {
            saveAccountSheet("alpha", "1", "迟到", "", false, listOf(second), visited = false) { ++checks == 1 }
            fail("late account result was committed")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(2, checks)
        }
        assertEquals(after, snapshotSummaries("alpha", emptyList()))
        assertTrue(shelf(key).first().isEmpty())
        assertEquals(0, offlineDirectory("alpha").first().last().entries)
        saveAccountSheet("alpha", "1", "我喜欢", "", true, listOf(first), visited = false)
        assertEquals(listOf(first), shelf("alpha:hearts").first())
        assertNull(savedAt(key))
    }

    @Test fun offlineCreditSearchReadsAcrossRoomPagesWithoutExposingIdsOrForeignLists() = isolated {
        val tracks = (1..1001).map { n ->
            Track("kg:privateId:$n:8", "合成条目 $n", "主唱", "合辑",
                artists = listOf(SongArtist("主唱"), SongArtist(if (n % 100 == 0) "Guest" else "同伴", "60000001")))
        }
        saveAccountSheet("alpha", "1", "我的歌单", "", false, tracks)
        saveAccountSheet("alpha", "2", "空列表", "", false, emptyList())
        saveAccountSheet("beta", "1", "另一账号", "", false, tracks.takeLast(50))
        val entries = offlineLists("alpha", offlineDirectory("alpha").first())
        var reads = 0
        suspend fun query(term: String) = findOffline("alpha", entries, term) { key, revision, after ->
            assertEquals("alpha:sheet:USER:1", key)
            reads++
            offlineCredits(key, revision, after)
        }
        val result = query(" guest ")
        assertEquals(4, reads)
        assertEquals(10, result.single().matches)
        assertEquals("guest", result.single().filter)
        assertEquals(1001, query("合辑").single().matches)
        assertTrue(query("privateId").isEmpty())
        assertTrue(query("60000001").isEmpty())
        assertTrue(query("另一账号").isEmpty())
        assertEquals(listOf(0, 1001), query("").map { it.entries })
    }

    @Test fun sameSizeReplacementBetweenSearchPagesCannotMixResults() = isolated {
        fun tracks(match: Int) = (1..257).map {
            Track("kg:${it.toString().padStart(4, '0')}:1:2", if (it == match) "合唱" else "独唱")
        }
        saveAccountSheet("alpha", "1", "歌曲", "", false, tracks(1))
        val old = offlineLists("alpha", offlineDirectory("alpha").first())
        var calls = 0
        expectConflict {
            findOffline("alpha", old, "合唱") { key, revision, after ->
                val block = offlineCredits(key, revision, after)
                if (++calls == 1) saveAccountSheet("alpha", "1", "歌曲", "", false, tracks(257))
                block
            }
        }
        assertEquals(2, calls)
        val new = offlineLists("alpha", offlineDirectory("alpha").first())
        assertEquals(1, findOffline("alpha", new, "合唱", ::offlineCredits).single().matches)
    }

    @Test fun automaticCleanupNeverTreatsAnOwnerAsALikePatternOrRemovesUnknownKinds() = isolated {
        val owner = "a_b"
        val outsiders = listOf("axb", "A_B", "a_b2")
        for (other in outsiders) saveAccountSheet(other, "1", "其他账号", "", false, listOf(first))
        saveAccountSheet(owner, "99", "我喜欢", "", true, listOf(second))
        val unknown = "$owner:sheet:FUTURE:1"
        saveSheet(SavedSheet(unknown, "未知列表", "", 1L))
        save(listOf(Entry(unknown, 1L, first)))
        for (id in 1..11) saveAccountSheet(owner, id.toString(), "普通列表", "", false, listOf(second))
        val expected = (11 downTo 2).map { "$owner:sheet:USER:$it" } + unknown
        assertEquals(expected, sheets(owner))
        assertEquals(expected, savedSheets(owner).first().map { it.shelf })
        assertEquals(listOf(first), shelf(unknown).first())
        assertEquals(listOf(second), shelf("$owner:hearts").first())
        for (other in outsiders) {
            val key = "$other:sheet:USER:1"
            assertEquals(listOf(key), sheets(other))
            assertEquals(listOf(first), shelf(key).first())
        }
    }

    @Test fun midnightBeforeOrDuringPublicationRollsBackReplacementsAndEviction() = isolated {
        withTimeout(5000) { Catalog.active.filterNotNull().first() }
        val day = Sheet(Kind.DAILY, CollectionInfo("2026-12-31", "示例推荐", ""), followsToday = true)
        snapshot(day, listOf(first))
        val before = savedAt(day.key)
        expectConflict { snapshot(day, listOf(second)) { false } }
        var checks = 0
        expectConflict { snapshot(day, listOf(second)) { ++checks == 1 } }
        assertEquals(2, checks)
        assertEquals(before, savedAt(day.key))
        assertEquals(listOf(first), shelf(day.key).first())

        repeat(9) { i ->
            snapshot(Sheet(Kind.ALBUM, CollectionInfo("album-$i", "示例专辑", "")), listOf(first))
        }
        val next = Sheet(Kind.DAILY, CollectionInfo("2027-01-01", "示例推荐", ""), followsToday = true)
        val shelves = sheets(day.owner)
        assertEquals(10, shelves.size)
        checks = 0
        expectConflict { snapshot(next, listOf(second)) { ++checks == 1 } }
        assertEquals(shelves, sheets(day.owner))
        assertNull(savedAt(next.key))
        shelves.forEach { assertEquals(listOf(first), shelf(it).first()) }
    }

    private suspend fun expectConflict(block: suspend () -> Unit) {
        try {
            block()
            fail("An unsafe cleanup was accepted")
        } catch (_: SnapshotChanged) {
            // The database must be unchanged after this exception.
        }
    }

    @Test fun countsOccurrencesAndEmptyListsWithoutCountingAnotherUserOrPinnedShelves() = isolated {
        val rows = listOf(first.copy(fileId = "1").asPlaylistRow(), first.copy(fileId = "2").asPlaylistRow())
        saveAccountSheet("a_b", "3", "曲目重复", "", false, rows)
        saveAccountSheet("a_b", "4", "空列表", "", false, emptyList())
        saveAccountSheet("a_b", "5", "我喜欢", "", true, rows)
        saveAccountSheet("axb", "3", "另一账号", "", false, rows)
        val preview = watchSnapshots("a_b", listOf(first.id)).first()
        assertEquals(2, preview.size)
        assertEquals(2, preview.sumOf { it.entries })
        val active = preview.single { it.entries == 2 }
        assertTrue(active.protectedByPlayer)
        val empty = preview.single { it.entries == 0 }
        assertFalse(empty.protectedByPlayer)
        removeSnapshots("a_b", listOf(empty), listOf(first.id)) { true }
        assertEquals(listOf(active), snapshotSummaries("a_b", listOf(first.id)))
        assertEquals(rows, shelf("a_b:hearts").first())
        assertEquals(rows, shelf("axb:sheet:USER:3").first())
    }

    @Test fun clearOnlyOrdinaryMetadataAndLeaveUnrelatedShelvesAndLaterSnapshotsUntouched() = isolated {
        val protectedShelves = listOf("local", "alpha:liked", "alpha:recent", "alpha:hearts", "beta:hearts")
        save(protectedShelves.map { Entry(it, 10L, first) })
        saveAccountSheet("alpha", "1", "我的歌单", "", false, listOf(first))
        saveAccountSheet("beta", "1", "其他歌单", "", false, listOf(second))
        val day = "alpha:sheet:DAILY:2026-06-01"
        saveSheet(SavedSheet(day, "每日推荐", "", 55L))
        save(listOf(Entry(day, 55L, second)))
        val preview = snapshotSummaries("alpha", emptyList())
        assertEquals(2, preview.size)
        saveAccountSheet("alpha", "3", "较新歌单", "", false, listOf(second))
        removeSnapshots("alpha", preview, emptyList()) { true }
        assertEquals(listOf("alpha:sheet:USER:3"), sheets("alpha"))
        for (row in preview) assertTrue(shelf(row.shelf).first().isEmpty())
        for (key in protectedShelves) assertEquals(listOf(first), shelf(key).first())
        assertEquals(listOf(second), shelf("alpha:sheet:USER:3").first())
        assertEquals(listOf(second), shelf("beta:sheet:USER:1").first())
    }

    @Test fun refreshPlaybackAndWrongAccountAllInvalidateOldConfirmation() = isolated {
        saveAccountSheet("alpha", "1", "示例", "", false, listOf(first))
        val selected = snapshotSummaries("alpha", emptyList())
        expectConflict { removeSnapshots("beta", selected, emptyList()) { true } }
        expectConflict { removeSnapshots("alpha", selected, listOf(first.id)) { true } }
        saveAccountSheet("alpha", "1", "示例", "", false, listOf(second))
        expectConflict { removeSnapshots("alpha", selected, emptyList()) { true } }
        assertEquals(listOf(second), shelf(selected.single().shelf).first())
        assertEquals(1, sheets("alpha").size)
    }

    @Test fun scopeChangeDuringDeletionRollsBackAllHeadersAndTrackEntries() = isolated {
        saveAccountSheet("alpha", "1", "歌单一", "", false, listOf(first))
        saveAccountSheet("alpha", "2", "歌单二", "", false, listOf(second))
        val selected = snapshotSummaries("alpha", emptyList())
        var checks = 0
        expectConflict { removeSnapshots("alpha", selected, emptyList()) { ++checks == 1 } }
        assertEquals(2, checks)
        assertEquals(selected, snapshotSummaries("alpha", emptyList()))
        assertEquals(listOf(first), shelf("alpha:sheet:USER:1").first())
        assertEquals(listOf(second), shelf("alpha:sheet:USER:2").first())
    }
}
