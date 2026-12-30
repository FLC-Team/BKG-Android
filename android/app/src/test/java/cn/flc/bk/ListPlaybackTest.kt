package cn.flc.bk

import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class ListPlaybackTest {
    private val blocked = Track("restricted:list:4", "不可用")
    private val first = Track("kg:abc:3:2", "甲", fileId = "11").asPlaylistRow()
    private val second = first.copy(fileId = "22").asPlaylistRow()
    private val other = Track("kg:bbb:9:1", "乙")
    private val rows = listOf(blocked, first, other, second)

    @Test fun onlyCollectionSurfacesAdoptTheDesktopQueue() {
        assertTrue(usesCollectionPlayback(null, hearts = true))
        assertFalse(usesCollectionPlayback(null, hearts = false))
        val expected = setOf(Kind.USER, Kind.PLAYLIST, Kind.RANK, Kind.DAILY, Kind.ARCHIVE)
        for (kind in Kind.entries) assertEquals(kind in expected, usesCollectionPlayback(kind, hearts = false))
    }

    @Test fun sortedAndFilteredClickUsesTheExactOriginalFileEntry() {
        assertEquals(first.recordingId, second.recordingId)
        val visible = rows.sortedByDescending { it.title }.filter { it.title == "甲" }
        val start = listStart(rows, visible[1], true, false) as ListStart.Collection
        assertEquals(listOf(first, other, second), start.queue)
        assertEquals(2, start.index)
        assertSame(second, start.queue[start.index])
    }

    @Test fun noActionForBlockedDisappearedReplacedOrAmbiguousEntries() {
        for (on in listOf(true, false)) {
            assertNull(listStart(rows, blocked, on, false))
            assertNull(listStart(rows.dropLast(1), second, on, false))
            assertNull(listStart(rows, first.copy(title = "旧条目"), on, false))
            assertNull(listStart(rows + first, first, on, false))
            assertNull(listStart(emptyList(), first, on, true))
        }
    }

    @Test fun aPartialPageOrDisabledSettingCannotOverwriteTheQueue() {
        assertEquals(ListStart.Single(second, false), listStart(rows, second, false, false))
        assertEquals(ListStart.Single(second, false), listStart(rows, second, false, true))
        assertEquals(ListStart.Single(second, true), listStart(rows, second, true, true))
    }

    @Test fun largeListDoesNotTruncateAtPageBoundariesOrUseTheVisualIndex() {
        val source = List(1001) { if (it % 50 == 1) blocked.copy(id = "restricted:list:$it") else Track("row:$it", "test") }
        val start = listStart(source, source.last(), true, false) as ListStart.Collection
        assertEquals(981, start.queue.size)
        assertEquals(980, start.index)
        assertEquals(source.filterNot { it.unavailable }, start.queue)
    }
}
