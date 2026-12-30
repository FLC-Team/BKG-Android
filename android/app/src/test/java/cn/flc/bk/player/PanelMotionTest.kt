package cn.flc.bk.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PanelMotionTest {
    @Test fun competingGesturesCannotMoveOrReleaseAnActiveOwner() {
        val panel = PanelMotion(true)
        val first = Any()
        val second = Any()
        panel.move(first, .6f)
        val held = panel.revision
        panel.move(second, 0f)
        panel.release(second)
        assertEquals(.6f, panel.progress, 0f)
        assertEquals(held, panel.revision)
        panel.move(first, .93f)
        panel.release(first)
        assertEquals(.93f, panel.progress, 0f)
        assertTrue(panel.revision > held)
    }

    @Test fun noMotionSettlesWithoutAFrameClockAfterCancellationAndDismissal() = runBlocking {
        val panel = PanelMotion(false)
        val touch = Any()
        panel.move(touch, .75f)
        panel.settle(open = true, motion = false, enterMs = 300, exitMs = 225)
        assertEquals(.75f, panel.progress, 0f)
        panel.release(touch)
        panel.settle(open = false, motion = false, enterMs = 300, exitMs = 225)
        assertEquals(0f, panel.progress, 0f)
        panel.settle(open = true, motion = false, enterMs = 300, exitMs = 225)
        assertEquals(1f, panel.progress, 0f)
        panel.move(touch, .4f)
        panel.release(touch)
        panel.settle(open = true, motion = false, enterMs = 300, exitMs = 225)
        assertEquals(1f, panel.progress, 0f)
    }

    @Test fun invalidSamplesDoNotClaimTheSurfaceAndOvershootStaysInsideTheWindow() {
        val panel = PanelMotion(false)
        panel.move(Any(), Float.NaN)
        panel.move(Any(), Float.POSITIVE_INFINITY)
        assertEquals(0, panel.revision)
        val finger = Any()
        panel.move(finger, 1.2f)
        assertEquals(1f, panel.progress, 0f)
        panel.move(finger, -.4f)
        assertEquals(0f, panel.progress, 0f)
    }
}
