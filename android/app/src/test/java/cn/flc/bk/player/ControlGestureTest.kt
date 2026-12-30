package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class ControlGestureTest {
    @Test fun onlyAnActualTapCanSeekWithoutLockingHorizontal() {
        val drag = PlayerDrag(8f)
        assertTrue(drag.canSeek)
        drag.move(-4f, 3f)
        assertTrue(drag.canSeek)
        drag.move(7f, -7f)
        assertNull(drag.axis)
        assertFalse(drag.canSeek)
        drag.move(0f, 0f)
        assertFalse(drag.canSeek)
    }

    @Test fun aQueueGestureNeverPlacesThePlayheadEvenIfItIsReversed() {
        val drag = PlayerDrag(8f)
        drag.move(-15f, -16f)
        assertNull(drag.axis)
        drag.move(-11f, -70f)
        assertEquals(PlayerAxis.Vertical, drag.axis)
        assertEquals(-1, drag.released(44f))
        assertFalse(drag.canSeek)
        drag.move(12f, -2f)
        assertEquals(0, drag.released(44f))
        assertFalse(drag.canSeek)
        drag.move(12f, 70f)
        assertFalse(drag.canSeek)
    }

    @Test fun aHorizontalPreviewCanReturnToItsStartButAnUpwardFinishCancelsIt() {
        val drag = PlayerDrag(8f)
        drag.move(7f, -7f)
        drag.move(12f, -3f)
        assertEquals(PlayerAxis.Horizontal, drag.axis)
        assertTrue(drag.canSeek)
        drag.move(1f, -2f)
        assertTrue(drag.canSeek)
        drag.move(23f, -50f)
        assertEquals(PlayerAxis.Horizontal, drag.axis)
        assertFalse(drag.canSeek)
        assertEquals(0, drag.released(44f))
    }
}
