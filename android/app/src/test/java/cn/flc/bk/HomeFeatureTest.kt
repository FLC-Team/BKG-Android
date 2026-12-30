package cn.flc.bk

import org.junit.Assert.*
import org.junit.Test

class HomeFeatureTest {
    @Test fun boundedTwoColumnRowsReserveTheWholeCjkHeadline() {
        for (window in listOf(740f, 840f, 1200f, 1320f)) {
            for (gap in listOf(8f, 16f, 32f)) {
                val width = (window - 64f - gap) * 1.8f / 2.8f
                for (scale in listOf(.85f, 1f, 1.35f)) {
                    val layout = featureLayout(width, scale, gap, 40f)
                    assertFalse(layout.stacked)
                    assertTrue(layout.record <= 252f)
                    assertTrue(layout.headline >= 21f)
                    assertTrue(layout.inset + layout.record + 5f + 6f * layout.headline * scale <= width)
                }
            }
        }
    }

    @Test fun narrowLargeTypeMovesTheRecordOutOfTheTextColumn() {
        for (width in listOf(212f, 240f, 280f, 320f, 360f)) {
            val layout = featureLayout(width, 1.8f, 32f, 40f)
            assertTrue(layout.stacked)
            assertEquals(40f, layout.headline, 0f)
            assertTrue(width - layout.inset * 2 - layout.record >= 90f)
        }
    }

    @Test fun aPhoneFitsNormalTypeAndTheSleeveScalesToThePane() {
        val small = featureLayout(280f, 1f, 20f, null)
        val large = featureLayout(390f, 1f, 20f, null)
        assertFalse(small.stacked)
        assertFalse(large.stacked)
        assertTrue(large.headline > small.headline)
        assertTrue(large.record > small.record)
        assertEquals(20f, featureLayout(540f, 1f, 22f, 20f).headline, 0f)
    }
}
