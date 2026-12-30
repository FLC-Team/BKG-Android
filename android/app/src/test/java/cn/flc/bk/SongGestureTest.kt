package cn.flc.bk

import androidx.compose.runtime.mutableStateOf
import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class SongGestureTest {
    private val tracks = listOf("a", "b", "c", "d", "e", "f").map { Track(it, it) }

    @Test fun dominantAxisAndDifferentActionThresholdsProtectVerticalScrolling() {
        assertTrue(horizontalSongSwipe(-35f, 10f, 9f))
        assertFalse(horizontalSongSwipe(12f, 15f, 9f))
        assertFalse(horizontalSongSwipe(8f, 2f, 9f))
        fun threshold(action: SongSwipeAction, sensitivity: Float = 1f) =
            songSwipeThreshold(action, sensitivity, 360f)
        assertTrue(threshold(SongSwipeAction.Actions) < threshold(SongSwipeAction.Queue))
        assertTrue(threshold(SongSwipeAction.Favorite) > threshold(SongSwipeAction.Queue))
        assertTrue(threshold(SongSwipeAction.Disabled).isInfinite())
        assertTrue(threshold(SongSwipeAction.Queue, .8f) < threshold(SongSwipeAction.Queue, 1.32f))
    }

    @Test fun releaseMustStillBeHorizontalAndInsideTheOriginalRow() {
        assertTrue(songSwipeInRow(-96f, 16f, 50f, 68f, 40f))
        assertFalse(songSwipeInRow(128f, 12f, 71f, 68f, 40f))
        assertFalse(songSwipeInRow(126f, 51f, 68f, 128f, 40f))
        assertFalse(songSwipeInRow(32f, 30f, 54f, 68f, 40f))
    }

    @Test fun rangeReversalRestoresOriginalHolesAndCrossingTheAnchorChangesSides() {
        val before = setOf("a", "d")
        val range = SongSelectionRange(before, tracks, setOf("a", "b", "c", "d", "f"), 2)
        assertTrue(range.extend(5))
        assertFalse(range.checked(4))
        assertEquals(setOf("a", "c", "d", "f"), range.result())
        range.extend(2)
        assertFalse(range.checked(5))
        assertTrue(range.checked(3))
        range.extend(0)
        assertEquals(setOf("a", "b", "c", "d"), range.result())
        assertFalse(range.extend(-1))
        assertFalse(range.extend(0))
    }

    @Test fun deselectionIsAPreviewUntilReleaseAndCannotOverwriteAPageChange() {
        val input = SongListInput(mutableStateOf(""), mutableStateOf(setOf("a", "b", "c", "e")))
        val selection = SongSelection(input, SelectableSongs(tracks, tracks))
        val range = SongSelectionRange(selection.ids, tracks, selection.visible.ids, 1)
        range.extend(5)
        assertEquals(setOf("a"), range.result())
        assertEquals(setOf("a", "b", "c", "e"), input.selected.value)
        range.extend(2)
        selection.applyRange(range)
        assertEquals(setOf("a", "e"), input.selected.value)
        input.changeFilter("new")
        selection.applyRange(range)
        assertTrue(input.selected.value.isEmpty())
    }

    @Test fun edgeScrollIsBoundedAndFastScrollNeverTargetsFooter() {
        assertEquals(-1f, rangeScrollSpeed(-10f, 320f, 52f), 0f)
        assertEquals(0f, rangeScrollSpeed(80f, 320f, 52f), 0f)
        assertEquals(0.5f, rangeScrollSpeed(294f, 320f, 52f), .001f)
        assertEquals(1f, rangeScrollSpeed(321f, 320f, 52f), 0f)
        assertEquals(0, fastSongIndex(-2f, 4000))
        assertEquals(3999, fastSongIndex(1.8f, 4000))
        assertEquals(50, fastSongIndex(.5f, 101))
        assertEquals(30f, fastSongSpan(40, 660, 66), 0f)
        assertEquals(29.5f, fastSongSpan(40, 693, 66), 0f)
        assertEquals(1f, fastSongSpan(40, 4000, 66), 0f)
    }

    @Test fun compactBarNeedsAnIntentionalReverseScrollAndStaysStillAtRest() {
        val state = SongBarScroll(2f)
        state.move(-120f)
        state.move(8f)
        assertFalse(state.visible)
        state.move(12f)
        assertTrue(state.visible)
        state.move(0f)
        state.move(-12f)
        assertTrue(state.visible)
        state.move(-26f)
        assertFalse(state.visible)
    }
}
