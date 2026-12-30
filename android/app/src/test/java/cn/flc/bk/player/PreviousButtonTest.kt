package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PreviousButtonTest {
    @Test fun usesExactTenSecondBoundaryIncludingShortTracksAndTheEnd() {
        assertFalse(restartsOnPrevious(true, true, false, 90000, 79999))
        for (position in listOf(80000L, 89999L, 90000L)) {
            assertTrue(restartsOnPrevious(true, true, false, 90000, position))
        }
        assertTrue(restartsOnPrevious(true, true, false, 5000, 0))
    }

    @Test fun uncertainAndUnavailableClocksDoNotStealNormalNavigation() {
        assertFalse(restartsOnPrevious(false, true, false, 90000, 80000))
        assertFalse(restartsOnPrevious(true, false, false, 90000, 80000))
        assertFalse(restartsOnPrevious(true, true, true, 90000, 80000))
        for (length in listOf(Long.MIN_VALUE, -1L, 0L))
            assertFalse(restartsOnPrevious(true, true, false, length, 0))
        for (position in listOf(Long.MIN_VALUE, -1L, 90001L, Long.MAX_VALUE))
            assertFalse(restartsOnPrevious(true, true, false, 90000, position))
    }
}
