package cn.flc.bk

import androidx.compose.runtime.mutableStateOf
import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class SongSelectionTest {
    private val first = Track("kg::1::entry:11", "甲", fileId = "11")
    private val second = first.copy(id = "kg::1::entry:22", fileId = "22")
    private val hidden = Track("kg::2:", "乙")
    private val locked = Track("restricted:1:8", "甲")
    private val tracks = listOf(locked, first, hidden, second)

    private fun input(query: String = "", ids: Set<String> = emptySet()) =
        SongListInput(mutableStateOf(query), mutableStateOf(ids))

    @Test fun visibleRowsExcludeLocksAndKeepChosenPlaylistOccurrencesInDisplayOrder() {
        val input = input("甲", tracks.mapTo(hashSetOf()) { it.id })
        val visible = SelectableSongs(tracks, tracks.reversed().filter { it.matches("甲") })
        val selection = SongSelection(input, visible)
        assertEquals(first.recordingId, second.recordingId)
        assertEquals(listOf("22", "11"), selection.songs.map { it.fileId })
        selection.prune()
        assertEquals(setOf(first.id, second.id), input.selected.value)
        selection.toggle(locked.id)
        selection.toggle(hidden.id)
        selection.toggle(first.id)
        assertEquals(setOf(second.id), input.selected.value)
    }

    @Test fun typingOrClearingAFilterInvalidatesEveryOldActionSynchronously() {
        val input = input("", setOf(first.id))
        val before = SongSelection(input, SelectableSongs(tracks, tracks))
        input.changeFilter("乙")
        assertFalse(before.current)
        before.all()
        before.toggle(first.id)
        assertTrue(input.selected.value.isEmpty())
        val found = SongSelection(input, SelectableSongs(tracks, listOf(hidden)))
        found.all()
        assertEquals(setOf(hidden.id), input.selected.value)
        input.changeFilter("")
        assertTrue(input.selected.value.isEmpty())
        found.all()
        assertTrue(input.selected.value.isEmpty())
    }

    @Test fun replacedContentCannotExpandTheSelectionOrReviveAnOldToolbar() {
        val input = input(ids = setOf(first.id, second.id))
        val before = SongSelection(input, SelectableSongs(tracks, tracks))
        before.retire()
        val updated = listOf(second, hidden)
        val now = SongSelection(input, SelectableSongs(updated, updated))
        assertEquals(listOf(second), now.songs)
        now.prune()
        before.all()
        before.clear()
        assertEquals(setOf(second.id), input.selected.value)
        now.clear()
        assertTrue(input.selected.value.isEmpty())
    }

    @Test fun ambiguousIdsAreNeverActionableEvenWhenOnlyOneMatchesTheFilter() {
        val invalid = first.copy(title = "另一项")
        val all = tracks + invalid
        val visible = SelectableSongs(all, all.filter { it.matches("甲") })
        assertEquals(setOf(first.id), visible.ambiguous)
        assertEquals(setOf(second.id), visible.ids)
        assertEquals(listOf(second), visible.chosen(setOf(first.id, second.id)))
    }

    @Test fun selectAllIsASnapshotOfLoadedMatchesAndDoesNotIncludeLaterPages() {
        fun row(i: Int) = Track("kg::$i:", "合成 $i", if (i % 2 == 0) "甲" else "乙")
        val page = (1..4096).map(::row)
        val input = input("甲")
        val visible = page.filter { it.matches("甲") }
        SongSelection(input, SelectableSongs(page, visible)).all()
        val more = page + row(4098)
        val selection = SongSelection(input, SelectableSongs(more, more.filter { it.matches("甲") }))
        assertEquals(2048, selection.ids.size)
        assertEquals(visible, selection.songs)
        assertFalse(row(4098).id in selection.ids)
    }
}
