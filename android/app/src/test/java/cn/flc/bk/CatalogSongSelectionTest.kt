package cn.flc.bk

import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class CatalogSongSelectionTest {
    private val first = Track("kg:one", "样本一", hash = "a".repeat(32))
    private val repeated = first.copy(title = "样本一的另一行")
    private val next = Track("kg:two", "样本二", hash = "b".repeat(32))
    private val locked = Track("restricted:sheet:1", "不可用")
    private val singles = mutableListOf<Track>()
    private val batches = mutableListOf<Pair<SongBatchAction, List<Track>>>()

    private fun CatalogSongRows.actions(signedIn: Boolean = true, current: () -> Boolean = { true }) =
        CatalogSongActions(this, SongSelection(input, SelectableSongs(slots, slots)), signedIn, current,
            { singles.add(it) }, { action, songs -> batches.add(action to songs) })

    @Test fun repeatedRecordingsCanBeChosenIndependentlyAndAlwaysResolveToOriginals() {
        val rows = CatalogSongRows(listOf(first, next, repeated, first), 1)
        rows.actions().click(2)
        assertSame(repeated, singles.single())
        rows.actions().toggle(2)
        val secondOccurrence = rows.actions()
        assertFalse(secondOccurrence.selected(0))
        assertTrue(secondOccurrence.selected(2))
        assertFalse(secondOccurrence.selected(3))
        secondOccurrence.batch(SongBatchAction.Add)
        assertSame(repeated, batches.single().second.single())
        secondOccurrence.click(0)
        secondOccurrence.batch(SongBatchAction.Play)
        assertEquals(1, batches.size)
        rows.actions().click(3)
        rows.actions().batch(SongBatchAction.Next)
        assertEquals(SongBatchAction.Next to listOf(first, repeated, first), batches.last())
        assertEquals(1, singles.size)
        assertTrue(rows.input.selected.value.isEmpty())
    }

    @Test fun loadedAndSelectedPlaySkipOnlyIneligibleRowsInDisplayOrder() {
        val rows = CatalogSongRows(listOf(locked, first, Track("", "无编号"), repeated, next), 1)
        val initial = rows.actions()
        assertEquals(3, initial.count)
        assertFalse(initial.selectable(0))
        initial.click(0)
        initial.toggle(2)
        assertTrue(singles.isEmpty())
        initial.playLoaded()
        initial.all()
        initial.playLoaded()
        rows.actions().batch(SongBatchAction.Play)
        val expected = SongBatchAction.Play to listOf(first, repeated, next)
        assertEquals(listOf(expected, expected), batches)
        assertTrue(rows.input.selected.value.isEmpty())
    }

    @Test fun appendRetainsOnlyOriginalChoicesButReplacementDropsEvenIdenticalIds() {
        val page = CatalogSongRows(listOf(first, next), 1)
        page.actions().all()
        val more = CatalogSongRows(page.tracks + repeated, 2, page)
        val current = more.actions()
        assertTrue(current.selected(0))
        assertTrue(current.selected(1))
        assertFalse(current.selected(2))
        val end = CatalogSongRows(more.tracks, 3, more)
        assertTrue(end.actions().selected(1))
        assertFalse(CatalogSongRows(page.tracks.toList(), 1, page).actions().selecting)
        assertFalse(CatalogSongRows(page.tracks, 1, end).actions().selecting)
        assertFalse(CatalogSongRows(listOf(first.copy(), next, repeated), 2, page).actions().selecting)
        assertFalse(CatalogSongRows(listOf(next, first, repeated), 2, page).actions().selecting)
        assertFalse(CatalogSongRows(page.tracks, 1).actions().selecting)
        current.batch(SongBatchAction.Play)
        assertEquals(listOf(first, next), batches.single().second)
    }

    @Test fun delayedPressCannotPlayOrModifyPreviousPageOrNewQuery() {
        var current = true
        val page = CatalogSongRows(listOf(first, next), 1)
        val initial = page.actions { current }
        current = false
        initial.all()
        initial.playLoaded()
        initial.click(0)
        initial.toggle(1)
        assertTrue(page.input.selected.value.isEmpty())
        current = true
        initial.toggle(0)
        val bar = page.actions { current }
        current = false
        bar.all()
        bar.click(0)
        SongBatchAction.entries.forEach(bar::batch)
        assertEquals(setOf(first.id), page.input.selected.value)
        assertTrue(singles.isEmpty())
        assertTrue(batches.isEmpty())
    }

    @Test fun guestsAndIncompleteMetadataCannotAddOrRemoveTracks() {
        val page = CatalogSongRows(listOf(first, repeated, next.copy(hash = null)), 1)
        page.actions().toggle(1)
        assertTrue(page.actions().allowAdd)
        val guest = page.actions(signedIn = false)
        assertFalse(guest.allowAdd)
        guest.batch(SongBatchAction.Add)
        guest.batch(SongBatchAction.Remove)
        guest.all()
        val incomplete = page.actions()
        assertFalse(incomplete.allowAdd)
        incomplete.batch(SongBatchAction.Add)
        incomplete.batch(SongBatchAction.Remove)
        assertTrue(batches.isEmpty())
    }
}
