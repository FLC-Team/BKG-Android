package cn.flc.bk

import org.junit.Assert.*
import org.junit.Test

class SongJumpTest {
    @Test fun usesMeasuredHeightAndPaddedLazyViewportIncludingOddPixelRounding() {
        assertEquals(-98, songCenterOffset(-12, 288, 80))
        assertEquals(-89, songCenterOffset(-12, 288, 97))
        assertEquals(-14, songCenterOffset(0, 80, 52))
        for (height in 1..300) {
            val top = -songCenterOffset(-12, 288, height)
            assertTrue(top >= -12 && top + height <= 288)
            assertTrue(276 - (2 * top + height) in 0..1)
        }
    }

    @Test fun tallerRowsStartAtViewportEdgeAndAnAbsentOccurrenceCannotAimAtAHeader() {
        assertEquals(12, songCenterOffset(-12, 88, 140))
        assertEquals(0, songCenterOffset(0, 88, 88))
        assertEquals(-1, SongListNavigation(-1, null).index)
        assertEquals(-1, SongListNavigation(4, null).index)
        assertEquals(2, SongListNavigation(0, "first").index)
        assertEquals(1002, SongListNavigation(1000, "last").index)
    }
}
