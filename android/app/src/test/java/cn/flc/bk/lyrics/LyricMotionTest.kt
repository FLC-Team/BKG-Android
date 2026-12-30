package cn.flc.bk.lyrics

import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.*
import org.junit.Test

class LyricMotionTest {
    @Test fun fitUsesBothWindowAxesPreservesLegacyFixedSpAndNeverWritesTheReducedSizeBack() {
        val base = LyricSettings()
        assertEquals(20, base.forViewport(390, 850).size)
        assertEquals(28, base.forViewport(1280, 800).size)
        assertEquals(22, base.forViewport(1600, 420).size)
        assertEquals(32, base.forViewport(1920, 1080).size)
        assertEquals(16, base.copy(size = 16).forViewport(300, 500).size)
        assertEquals(32, base.size)
        val saved = base.copy(size = 24, fitLyricSize = false)
        assertSame(saved, saved.forViewport(390, 850))
        assertEquals(40, base.copy(size = 64).forViewport(390, 850).size)
    }

    @Test fun discontinuitiesUseStrictDesktopThresholdsAndDoNotMutateTheLastPublication() {
        val clock = LyricPublication(2_500)
        assertFalse(clock.jumpsTo(2_250))
        assertFalse(clock.jumpsTo(3_500))
        assertTrue(clock.jumpsTo(2_249))
        assertTrue(clock.jumpsTo(3_501))
        clock.previous = 3_501
        assertFalse(clock.jumpsTo(3_601))
    }

    @Test fun independentFadesCannotOutliveAFastLine() {
        assertEquals(300, lyricFade(300, null))
        assertEquals(220, lyricFade(220, 400L))
        assertEquals(240, lyricFade(300, 240))
        assertEquals(80, lyricFade(220, 80))
        assertEquals(0, lyricFade(220, -1))
    }

    @Test fun scaleKeepsTheChosenTextEdgeFixedInBothLayoutDirections() {
        val start = LyricSettings(centered = false)
        val end = start.copy(alignEnd = true)
        for (direction in LayoutDirection.entries) {
            val edge = if (direction == LayoutDirection.Ltr) 0f else 1f
            assertEquals(edge, start.lyricOrigin(direction).pivotFractionX, 0f)
            assertEquals(1f - edge, end.lyricOrigin(direction).pivotFractionX, 0f)
            assertEquals(.5f, end.copy(centered = true).lyricOrigin(direction).pivotFractionX, 0f)
        }
    }

    @Test fun liveWheelUsesPhysicalEdgesAndPreservesTheStraightPreference() {
        val saved = LyricSettings(wheel = true, centered = true)
        for (direction in LayoutDirection.entries) {
            assertSame(saved, saved.atWheel(null, direction))
            for (mirror in listOf(false, true)) {
                val wheel = LyricWheel(360, 720, 58, mirrored = mirror)
                val display = saved.atWheel(wheel, direction)
                assertFalse(display.centered)
                assertEquals(mirror == (direction == LayoutDirection.Rtl), display.alignEnd)
                assertTrue(saved.centered)
            }
        }
    }

    @Test fun captionScaleFollowsTheMainTextButKeepsSmallPhoneFontsReadable() {
        val desktop = LyricSettings(size = 32, wheel = true)
        assertEquals(15.36f, desktop.captionType(true).size.value, .001f)
        assertEquals(17.6f, desktop.captionType(false).size.value, .001f)
        assertEquals(2, desktop.captionType(false).lines)
        assertEquals(1, desktop.captionType(true).lines)
        assertEquals(1, desktop.captionType(false, 1).lines)
        assertEquals(12f, LyricSettings(size = 16).captionType(true).size.value, .001f)
        assertEquals(13f, LyricSettings(size = 16).captionType(false).size.value, .001f)
    }

    @Test fun wheelInkFollowsTheSameContinuousPositionAsTheHand() {
        assertEquals(1f, wheelInkOpacity(0f, 3), 0f)
        assertEquals(.715f, wheelInkOpacity(1.5f, 3), .0001f)
        assertEquals(.715f * .92f, wheelInkOpacity(-1.5f, 3), .0001f)
        for (count in 1..5) {
            val fade = (0..100).map { wheelInkOpacity(count * it / 100f, count) }
            assertTrue(fade.all { it in 0f..1f })
            assertTrue(fade.zipWithNext().all { (a, b) -> a >= b })
        }
    }

    @Test fun desktopBasePaddingAndPeakSizeDoNotChangeTheSavedValuesOrTheWheel() {
        val style = LyricSettings(size = 24, spacing = 12)
        assertEquals(27f, style.lyricSize.value, 0f)
        assertEquals(36.45f, style.lyricHeight.value, .001f)
        assertEquals(32f, style.lyricGap.value, 0f)
        assertEquals(22f, style.copy(spacing = 2).lyricGap.value, 0f)
        assertEquals(46f, style.copy(spacing = 26).lyricGap.value, 0f)
        assertEquals(24f, style.copy(wheel = true).lyricSize.value, 0f)
        assertEquals(12f, style.copy(wheel = true).lyricGap.value, 0f)
        assertEquals(12, style.spacing)
        assertEquals(24, style.size)
    }

    @Test fun activeAndAdjacentLyricsKeepTheDesktopDirectionAndScreenWidthRatios() {
        assertEquals(LyricDepth(), lyricDepth(0, 412, 25))
        assertEquals(LyricDepth(), lyricDepth(-2, 412, 25, current = true))
        val centre = lyricDepth(0, 412, 25, current = false)
        assertEquals(1f, centre.scale * 1.125f, .001f)
        assertEquals(0f, centre.blur, 0f)
        val sung = lyricDepth(-1, 360, 25)
        val next = lyricDepth(1, 360, 25)
        assertEquals(.95f, sung.scale * 1.125f, .0001f)
        assertEquals(.92f, next.scale * 1.125f, .0001f)
        assertEquals(.9f, sung.opacity, .0001f)
        assertEquals(.85f, next.opacity, .0001f)
        assertEquals(.6f, sung.blur, .0001f)
        assertEquals(.36f, next.blur, .0001f)
        assertTrue(lyricDepth(1, 800, 25).blur > next.blur)
        assertTrue(lyricDepth(-2, 360, 25).blur > sung.blur)
        assertTrue(lyricDepth(2, 360, 25).scale < next.scale)
        for (row in -12..12) {
            val edge = lyricDepth(row, 1400, 100)
            assertTrue(edge.opacity in 0f..1f && edge.scale in .7f..1f)
            assertTrue(edge.blur in 0f..6f)
            assertEquals(0f, lyricDepth(row, 1400, 0).blur, 0f)
        }
    }

    @Test fun wheelKeepsItsGeometryAndBlurCanBeDisabledWithoutChangingDepth() {
        val near = lyricDepth(1, 600, 25, wheelNeighbours = 3)
        val far = lyricDepth(3, 600, 25, wheelNeighbours = 3)
        assertEquals(1f, near.scale, 0f)
        assertEquals(1f, far.opacity, 0f)
        assertTrue(near.blur > 0f && near.blur < far.blur)
        assertEquals(LyricDepth(), lyricDepth(-3, 600, 0, wheelNeighbours = 3))
        assertEquals(0, defaultLyricBlur(30))
        assertEquals(25, defaultLyricBlur(31))
        assertEquals(25, legacyBlurPercent(2))
        assertEquals(50, legacyBlurPercent(4))
        assertEquals(.8f * 17f / 25f, lyricDepth(1, 800, 17).blur, .0001f)
        assertEquals(6f, lyricDepth(-6, 1360, 100).blur, 0f)
    }

    @Test fun normalShiftAndNearbySeekDecelerateAndStopWithoutOvershoot() {
        val shift = lyricShift(false)
        assertEquals(450, shift.durationMillis)
        assertEquals(240, lyricShift(true).durationMillis)
        assertEquals(450, lyricShift(false, 2_000L).durationMillis)
        assertEquals(124, lyricShift(false, 200L).durationMillis)
        assertEquals(18, lyricShift(false, 30L).durationMillis)
        assertEquals(0, lyricShift(false, 0L).durationMillis)
        assertEquals(240, lyricShift(true, 30L).durationMillis)
        assertTrue(shift.easing.transform(.5f) > .9f)
        val steps = (0..100).map { shift.easing.transform(it / 100f) }
        assertTrue(steps.all { it in 0f..1f })
        assertTrue(steps.zipWithNext().all { (a, b) -> a <= b + .00001f })
    }
}
