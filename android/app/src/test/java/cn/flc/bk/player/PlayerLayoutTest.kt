package cn.flc.bk.player

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class PlayerLayoutTest {
    @Test fun aSecondLineLeavesSpaceForControlsAndTheLyricViewport() {
        assertTrue(layout(400, 755).twoLineTitle)
        assertFalse(layout(400, 650).twoLineTitle)
        assertFalse(layout(400, 755, scale = 2f).twoLineTitle)
        assertTrue(layout(900, 530).twoLineTitle)
        assertFalse(layout(900, 424).twoLineTitle)
    }

    private fun layout(width: Int, height: Int, scale: Float = 1f, compact: Boolean = false) =
        PlayerLayout(width.toFloat(), height.toFloat(), scale, compact)

    @Test fun panelBreakpointsRespectTheAvailableViewport() {
        assertFalse(layout(599, 320).dual)
        assertTrue(layout(600, 320).dual)
        assertFalse(layout(600, 840).dual)
        assertFalse(layout(839, 1000).dual)
        assertTrue(layout(840, 1000).dual)
        assertFalse(layout(845, 900).simple)
        assertTrue(layout(845, 900, compact = true).simple)
    }

    @Test fun fullButtonSetMustFitItsActualHalfOfTheWindow() {
        val split = layout(600, 500)
        assertEquals(244f, split.transportWidth, 0f)
        assertTrue(split.simple)
        assertFalse(split.large)
        assertFalse(layout(632, 500).simple)
        assertTrue(layout(300, 560).simple)
        assertTrue(layout(320, 560).large)
        assertTrue(layout(312, 560, scale = 2f, compact = true).narrow)
    }

    @Test fun artworkIsThePageControlSoEvenTheSmallestHeaderFitsIndependentTargets() {
        assertEquals(18.dp, PlayerGlyph)
        assertEquals(cn.flc.bk.PageGlyph, PlayerGlyph)
        assertEquals(48.dp, PlayerTarget)
        assertEquals(24.dp, PlayGlyphLarge)
        assertEquals(cn.flc.bk.PageHeroGlyph, PlayGlyphLarge)
        // Collapse, mode, queue and settings. A wider layout adds the mode disclosure.
        for (width in listOf(240, 256, 320, 392, 420)) {
            for (font in listOf(1f, 2f)) {
                val header = layout(width, 600, font, compact = true)
                val count = if (header.narrow) 4 else 5
                assertTrue(width - 16 >= count * PlayerTarget.value)
            }
        }
    }

    @Test fun shortViewsRetainTheTimelineAndTransportInOneRow() {
        val single = layout(540, 320)
        assertTrue(single.inline)
        assertEquals(48, single.stripHeight)
        assertTrue(single.simple)
        assertTrue(layout(600, 250).inline)
        assertTrue(layout(540, 220).titleInHeader)
        assertFalse(layout(420, 220).titleInHeader)
        assertFalse(layout(600, 320).inline)
        assertTrue(layout(600, 320, scale = 2f).inline)
        assertFalse(layout(250, 230).inline)
        assertEquals(96, layout(340, 480, compact = true).stripHeight)
        assertEquals(128, layout(340, 480).stripHeight)
    }

    @Test fun touchTargetsSurviveWindowAndFontVariations() {
        for (width in listOf(256, 280, 312, 320, 390, 512, 599, 600, 640, 840, 1200)) {
            for (height in listOf(220, 270, 324, 400, 440, 600, 880)) {
                for (font in listOf(1f, 1.5f, 2f)) {
                    val layout = layout(width, height, font)
                    val buttons = if (layout.simple) 3 else 5
                    val minimum = buttons * 48 + (if (layout.large) 20 else 0) + (if (layout.inline) 80 else 0)
                    assertTrue("width=$width height=$height", layout.transportWidth >= minimum)
                }
            }
        }
    }

    @Test fun clockLabelsMoveOutOfTheSliderWhenDigitsWouldCrowdIt() {
        assertTrue(clocksFit(160f, 1f, 5))
        assertFalse(clocksFit(150f, 1f, 5))
        assertFalse(clocksFit(160f, 1f, 6))
        assertFalse(clocksFit(220f, 2f, 5))
        assertTrue(clocksFit(240f, 2f, 5))
    }
}
