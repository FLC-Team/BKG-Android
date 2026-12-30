package cn.flc.bk

import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Test

class FoldLayoutTest {
    private val viewport = IntRect(12, 32, 1232, 896)

    @Test fun aWideDisplayAloneNeverCreatesAHinge() {
        for (width in listOf(599, 600, 839, 840, 1199, 1200, 1800)) {
            val window = IntRect(0, 0, width, 600)
            assertEquals(SafePanes(window), safePanes(window, emptyList(), 1f))
        }
    }

    @Test fun thinVerticalFoldIsStillASeparatorInsideInsets() {
        val fold = FoldBarrier(IntRect(600, 0, 600, 920), true)
        assertEquals(SafePanes(IntRect(12, 32, 600, 896), IntRect(600, 32, 1232, 896)),
            safePanes(viewport, listOf(fold), 2f))
    }

    @Test fun tabletopLeavesTheOccludedBandEmpty() {
        val hinge = FoldBarrier(IntRect(0, 460, 1300, 500), false)
        assertEquals(SafePanes(IntRect(12, 32, 1232, 460), IntRect(12, 500, 1232, 896)),
            safePanes(viewport, listOf(hinge), 1.5f))
    }

    @Test fun ignoresSeparatorsOutsideVisibleArea() {
        val outside = listOf(
            FoldBarrier(IntRect(0, 900, 1300, 910), false),
            FoldBarrier(IntRect(0, 0, 12, 1000), true),
            FoldBarrier(IntRect(100, 0, 90, 920), true)
        )
        assertEquals(SafePanes(viewport), safePanes(viewport, outside, 1f))
    }

    @Test fun dropsSmallSliversEvenWhenNeitherPanelMeetsTheMinimum() {
        val edge = FoldBarrier(IntRect(200, 0, 218, 920), true)
        assertEquals(SafePanes(viewport.copy(left = 218)), safePanes(viewport, listOf(edge), 2f))
        val short = FoldBarrier(IntRect(0, 410, 1300, 430), false)
        assertEquals(SafePanes(viewport.copy(top = 430)), safePanes(viewport, listOf(short), 3f))
    }

    @Test fun keepsTwoUsablePanesInReadingOrderWithMultipleSeparators() {
        val first = FoldBarrier(IntRect(60, 0, 65, 920), true)
        val second = FoldBarrier(IntRect(628, 0, 640, 920), true)
        val expected = SafePanes(viewport.copy(left = 65, right = 628), viewport.copy(left = 640))
        assertEquals(expected, safePanes(viewport, listOf(second, first, second), 2f))
    }
}
