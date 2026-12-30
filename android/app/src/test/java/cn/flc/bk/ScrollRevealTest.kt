package cn.flc.bk

import org.junit.Assert.*
import org.junit.Test

class ScrollRevealTest {
    @Test fun reversalAcrossRowBoundariesUsesTheIndexBeforeTheOffset() {
        val motion = RevealMotion()
        assertFalse(motion.moved(0, 3, 2f, 0))
        assertFalse(motion.moved(1, -130, 2f, 8))
        assertTrue(motion.moved(-1, 130, 2f, 16))
        assertTrue(motion.moved(0, -1, 2f, 24))
        assertFalse(motion.moved(0, -1, 2f, 180))
        assertFalse(motion.moved(0, 1, 2f, 600))
    }

    @Test fun flingThresholdUsesElapsedTimeAndDensityAndSettlesAfterTheFling() {
        for (frame in listOf(8, 11, 16)) {
            val motion = RevealMotion()
            val tick = frame.toLong()
            assertFalse(motion.moved(0, 1, 2f, 0))
            assertFalse(motion.moved(0, 2 * frame, 2f, tick))
            assertTrue(motion.moved(0, 4 * frame, 2f, tick * 2))
            assertTrue(motion.moved(0, 1, 2f, tick * 3))
            assertFalse(motion.moved(0, 1, 2f, 250))
            assertTrue(motion.moved(3, -18, 2f, 260))
        }
    }
}
