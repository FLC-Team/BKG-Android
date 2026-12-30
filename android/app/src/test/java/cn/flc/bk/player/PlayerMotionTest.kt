package cn.flc.bk.player

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.*
import org.junit.Test

class PlayerMotionTest {
    @Test fun aRailChangeRebasesTheCoverWithoutJumpingOnCommitOrOnReverse() {
        val route = CoverRoute()
        val mini = Rect(100f, 610f, 142f, 652f)
        val withRail = Rect(200f, 80f, 600f, 480f)
        val full = Rect(120f, 40f, 600f, 520f)
        val held = route.frame(mini, withRail, .5f, expanded = false)
        assertEquals(held, route.frame(mini, full, .5f, expanded = true))
        assertEquals(full, route.frame(mini, full, 1f, expanded = true))
        assertEquals(full, route.frame(mini, withRail, 1f, expanded = false))
        val half = route.frame(mini, withRail, .5f, expanded = false)
        assertEquals((mini.width + full.width) / 2, half.width, .01f)
        assertEquals(mini, route.frame(mini, withRail, 0f, expanded = false))
    }

    @Test fun aPendingOrConfirmedChoiceAlwaysKeepsTheRealPlayer() {
        val song = Track("fixture", "甲")
        val failure = PlaybackState(failed = song)
        assertSame(song, failure.firstFailure)
        assertNull(failure.copy(pending = song).firstFailure)
        assertNull(failure.copy(sessionActive = true).firstFailure)
        assertNull(failure.copy(queue = listOf(song), currentIndex = 0).firstFailure)
        assertNull(failure.copy(queue = listOf(song)).firstFailure)
        assertNull(PlaybackState().firstFailure)
    }

    @Test fun anUncommittedDragCanReverseAndLandBackAtItsStartingPoint() {
        val drag = PlayerDrag(8f)
        drag.move(0f, -6f)
        assertNull(drag.axis)
        drag.move(0f, -90f)
        assertEquals(PlayerAxis.Vertical, drag.axis)
        assertEquals(.45f, drag.progress(0f, 200f), .0001f)
        drag.move(0f, -16f)
        assertEquals(.08f, drag.progress(0f, 200f), .0001f)
        assertEquals(0, drag.released(44f))
        drag.move(0f, 0f)
        assertEquals(0f, drag.progress(0f, 200f), 0f)
    }

    @Test fun interruptedExpansionContinuesFromTheRenderedFractionAndStaysBounded() {
        val drag = PlayerDrag(8f)
        drag.move(3f, 60f)
        assertEquals(.4f, drag.progress(.7f, 200f), .0001f)
        assertEquals(1, drag.released(44f))
        drag.move(0f, 3000f)
        assertEquals(0f, drag.progress(1f, 200f), 0f)
        drag.move(0f, -3000f)
        assertEquals(1f, drag.progress(0f, 200f), 0f)
        assertEquals(-1, drag.released(44f))
        assertEquals(.7f, drag.progress(.7f, 0f), 0f)
    }

    @Test fun aDiagonalOrAmbiguousFinishCannotAccidentallyChangeTheSong() {
        val drag = PlayerDrag(8f)
        drag.move(-70f, 68f)
        assertNull(drag.axis)
        assertEquals(0, drag.released(44f))
        drag.move(-90f, 22f)
        assertEquals(PlayerAxis.Horizontal, drag.axis)
        assertEquals(-1, drag.released(44f))
        assertEquals(1f, drag.progress(1f, 200f), 0f)
        drag.move(-55f, 110f)
        assertEquals(PlayerAxis.Horizontal, drag.axis)
        assertEquals(0, drag.released(44f))
        drag.move(44f, 0f)
        assertEquals(0, drag.released(44f))
    }

    @Test fun motionStopsWhenBackgroundedReadingOrSavingPower() {
        assertTrue(playerMotionAllowed(true, false, false, true))
        assertFalse(playerMotionAllowed(false, false, false, true))
        assertFalse(playerMotionAllowed(true, true, false, true))
        assertFalse(playerMotionAllowed(true, false, true, true))
        assertFalse(playerMotionAllowed(true, false, false, false))
    }

    @Test fun aFailedPreviewReversesNavigationWithoutReplayingAnOlderDirection() {
        assertEquals(TrackChange.PREVIOUS, TrackChange.NEXT.rollback())
        assertEquals(TrackChange.NEXT, TrackChange.PREVIOUS.rollback())
        for (kind in listOf(TrackChange.SHUFFLE, TrackChange.AUTO, TrackChange.SELECT)) {
            assertEquals(TrackChange.AUTO, kind.rollback())
        }
    }
}
