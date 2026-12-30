package cn.flc.bk.lyrics

import org.junit.Assert.*
import org.junit.Test

class FloatingLineMotionTest {
    private val old = FloatingStage(240, 108, 4f, 64f, 104f, 10f, 60f, .5f)
    private val fresh = FloatingStage(320, 124, 8f, 68f, 118f, 32f, 20f, .5f)

    @Test fun actualPreviewIsPromotedFromItsMeasuredOriginOnEitherEdge() {
        for (alignment in listOf(0f, .5f, 1f)) {
            val shift = old.copy(alignment = alignment).shiftTo(fresh, true, 3f)
            assertEquals(60f + 80f * alignment, shift.entryX + fresh.primaryLeft * shift.scale, .001f)
            assertEquals(84f, shift.entryY + (fresh.top + fresh.split) / 2, .001f)
            assertEquals(-67f, shift.exitY, 0f)
            assertEquals(59f, shift.secondaryY, 0f)
            assertEquals(.8f, shift.scale, 0f)
        }
    }

    @Test fun annotationsAndSingleRowsExitTogetherWithoutPromotion() {
        val shift = old.shiftTo(fresh, false, 2f)
        assertEquals(FloatingShift(-106f, 118f, 0f, 1f, 118f), shift)
        assertEquals(shift, old.copy(split = old.bottom).shiftTo(fresh, true, 2f))
    }
}
