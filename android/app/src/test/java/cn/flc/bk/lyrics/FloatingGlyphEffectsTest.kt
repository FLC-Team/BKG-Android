package cn.flc.bk.lyrics

import kotlin.math.ceil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingGlyphEffectsTest {
    @Test fun strokeDepthAndRadiusUseDpAndAnglesRunClockwiseFromTheRight() {
        val default = FloatingEffects().glyphStyle(2f, null)
        assertEquals(2f, default.strokePx, 0f)
        assertEquals(0, default.shadowArgb ushr 24)
        val effects = FloatingEffects(strokeWidth = 200, shadowEnabled = true, shadowDepth = 8, shadowRadius = 40)
        val style = effects.glyphStyle(1.5f, null)
        assertEquals(3f, style.strokePx, 0f)
        assertEquals(60f, style.radiusPx, 0f)
        assertEquals(8.48528f, style.dx, .0001f)
        assertEquals(-8.48528f, style.dy, .0001f)
        val axes = listOf(12f to 0f, 0f to 12f, -12f to 0f, 0f to -12f, 12f to 0f)
        axes.forEachIndexed { i, (x, y) ->
            val facing = effects.copy(shadowDirection = i * 90).glyphStyle(1.5f, null)
            assertEquals(x, facing.dx, .0001f)
            assertEquals(y, facing.dy, .0001f)
        }
    }

    @Test fun opacityIsIndependentOfArtworkAlphaAndCoverFallbackMatchesTheCustomColor() {
        val effects = FloatingEffects(strokeWidth = 0, shadowEnabled = true, shadowColor = "#aA13cd")
        val fallback = effects.glyphStyle(2f, null)
        assertEquals(0f, fallback.strokePx, 0f)
        assertEquals(0x80aa13cd.toInt(), fallback.shadowArgb)
        assertEquals(fallback, effects.copy(shadowColorMode = "custom").glyphStyle(2f, 0xffabcdef.toInt()))
        for (sample in listOf(0xffabcdef.toInt(), 0x42abcdef, 0x00abcdef)) {
            assertEquals(0x80abcdef.toInt(), effects.glyphStyle(2f, sample).shadowArgb)
            assertEquals(0, effects.copy(shadowOpacity = 0).glyphStyle(2f, sample).shadowArgb ushr 24)
            assertEquals(255, effects.copy(shadowOpacity = 100).glyphStyle(2f, sample).shadowArgb ushr 24)
        }
    }

    @Test fun reserveOnlyTheMissingSpaceOnTheProjectedSideWithoutSqueezingTheText() {
        val style = FloatingEffects(shadowEnabled = true).glyphStyle(2f, null)
        assertEquals(61, style.shadowInset(60f, 320, 12, 0, 50))
        assertEquals(-49, style.shadowInset(-60f, 320, 12, 0, 50))
        assertEquals(0, style.shadowInset(-8f, 320, 12, 0, 50))
        assertEquals(0, style.shadowInset(0.00001f, 320, 0, 0, 50))
        assertEquals(40, style.shadowInset(60f, 90, 5, 5, 30))
        assertEquals(-10, style.shadowInset(-60f, 90, 5, 5, 70))
        assertEquals(0, style.shadowInset(60f, 60, 5, 5, 70))
        assertEquals(0, style.copy(shadowArgb = 0x123456).shadowInset(60f, 320, 12, 0, 50))
    }

    @Test fun typicalTextKeepsEveryPixelButLargeMasksIncludeTheBlurMarginInTheBudget() {
        assertEquals(1, floatingMaskStep(800, 140, 0f))
        assertEquals(1, floatingMaskStep(800, 140, 18f))
        val sizes = listOf(8192 to 70, 800 to 1100, 4096 to 4096, Int.MAX_VALUE to Int.MAX_VALUE)
        for ((width, height) in sizes) for (radius in listOf(0f, 20f, 160f)) {
            val step = floatingMaskStep(width, height, radius)
            assertTrue(step > 0 && step and (step - 1) == 0)
            assertTrue(radius / step <= 20f)
            val margin = if (radius == 0f) 0L else (ceil(radius * 4f / step).toLong() + 2) * 2
            val w = (width - 1) / step + 1L + margin
            val h = (height - 1) / step + 1L + margin
            val limit = if (radius == 0f) 1024 * 1024 else 384 * 1024
            assertTrue(w in 1L..4096L && h in 1L..4096L && w * h <= limit)
        }
    }
}
