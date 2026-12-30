package cn.flc.bk.lyrics

import org.junit.Assert.assertEquals
import org.junit.Test

class LyricFollowTest {
    private fun policy(
        browsing: Boolean = false, dragging: Boolean = false, focused: Boolean = false,
        editing: Boolean = false, scrolling: Boolean = false
    ) = lyricFollow(browsing, dragging, focused, editing, scrolling)

    @Test fun automaticCenteringNeverStartsManualBrowseOrHoldsControls() {
        assertEquals(LyricFollow.FOLLOW, policy())
        assertEquals(LyricFollow.FOLLOW, policy(scrolling = true))
    }

    @Test fun onlyASettledManualBrowseStartsTheReturnDelay() {
        assertEquals(LyricFollow.HOLD, policy(dragging = true))
        assertEquals(LyricFollow.HOLD, policy(browsing = true, dragging = true, scrolling = true))
        assertEquals(LyricFollow.HOLD, policy(browsing = true, scrolling = true))
        assertEquals(LyricFollow.COUNTDOWN, policy(browsing = true))
        assertEquals(LyricFollow.FOLLOW, policy(browsing = false))
    }

    @Test fun progressPreviewTakesPrecedenceOverTheBrowseTimeoutAndFling() {
        for (scrolling in listOf(false, true)) {
            assertEquals(LyricFollow.FOLLOW, lyricFollow(
                browsing = true, dragging = false, focused = false, editing = false,
                scrolling = scrolling, previewing = true
            ))
        }
    }

    @Test fun onlyANewConfirmedSeekInterruptsBrowsingAndOnlyAfterOtherWorkEnds() {
        fun follow(
            current: Long, visible: Boolean = true, preview: Boolean = false,
            touching: Boolean = false, editing: Boolean = false
        ) = shouldFollowSeek(current, 7L, visible, preview, touching, editing)

        assertEquals(false, follow(7))
        assertEquals(false, follow(8, visible = false))
        assertEquals(false, follow(8, preview = true))
        assertEquals(false, follow(9, touching = true))
        assertEquals(false, follow(9, editing = true))
        assertEquals(true, follow(9))
        assertEquals(false, shouldFollowSeek(9, 9, true, false, false, false))
    }

    @Test fun editingAndKeyboardFocusTakePrecedenceOverFollowAndCountdown() {
        for (browsing in listOf(true, false)) {
            assertEquals(LyricFollow.HOLD, policy(browsing, focused = true))
            assertEquals(LyricFollow.HOLD, policy(browsing, editing = true))
        }
    }
}
