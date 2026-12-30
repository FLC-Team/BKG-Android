package cn.flc.bk.lyrics

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan
import org.junit.Assert.*
import org.junit.Test

class LyricLayoutTest {
    private fun LyricTimeline.at(ms: Long, offset: Int = 0) = rows.interval(ms, activeIndex(ms, offset), offset)

    @Test fun firstLayoutStartsAtTheCalibratedVisibleRowOrInsertedMeter() {
        fun LyricTimeline.first(ms: Long) = rows.target(screenFrame(ms, 200, animated = false))
        assertEquals(0, LyricTimeline(emptyList()).first(50_000))
        assertEquals(0, LyricTimeline(listOf(LyricLine(0, ""))).first(50_000))
        val timeline = LyricTimeline(listOf(
            LyricLine(500, ""), LyricLine(24_200, "A", 26_000), LyricLine(50_000, "B"),
            LyricLine(51_000, ""), LyricLine(52_000, "", translation = "译文"),
            LyricLine(53_000, "C"), LyricLine(54_000, "")
        ))
        assertEquals(0, timeline.first(8_000))   // intro
        assertEquals(0, timeline.first(25_799))
        assertEquals(1, timeline.first(25_800))  // interlude, still on source A
        assertEquals(1, timeline.first(49_800))
        assertEquals(2, timeline.first(50_800))  // blank marker points to the caption
        assertEquals(2, timeline.first(51_800))
        assertEquals(3, timeline.first(52_800))
        assertEquals(3, timeline.first(56_000))
    }

    @Test fun introAndRepeatedMarkersStayOnOneClockAcrossPausesAndPreviews() {
        val timeline = LyricTimeline(listOf(
            LyricLine(500, ""), LyricLine(2400, " "), LyricLine(24_200, "图形 A", 26_000),
            LyricLine(27_500, ""), LyricLine(38_000, ""), LyricLine(50_000, "图形 B")
        ))
        val intro = timeline.at(8_000, 200)!!
        assertEquals("前奏", intro.label)
        assertEquals(16L, intro.seconds)
        assertEquals(1 / 3f, intro.progress, .0001f)
        assertEquals(1L, timeline.at(23_999, 200)!!.seconds)
        assertNull(timeline.at(24_000, 200))
        val middle = timeline.at(38_000)!!
        assertEquals("间奏", middle.label)
        assertEquals(26_000L, middle.startMs)
        assertEquals(.5f, middle.progress, .0001f)
        assertEquals(0f, timeline.at(26_000)!!.progress, 0f)
        assertEquals(middle, timeline.at(38_000))
        assertEquals(1L, timeline.at(50_499, -500)!!.seconds)
        assertNull(timeline.at(50_500, -500))
        assertEquals(2, timeline.rows.size)
        assertEquals(listOf(2, -1, 5), (0..2).map { timeline.rows.sourceAt(it, middle.slot) })
        assertEquals(listOf(2, 5), (0..1).map { timeline.rows.sourceAt(it, null) })
        assertEquals(5, timeline.activeIndex(50_000, 0))
        assertEquals(1, timeline.rows.target(5))
    }

    @Test fun blankRunsNeverOverrideTheVocalGapOrInventATrailingBridge() {
        val timeline = LyricTimeline(
            listOf(LyricLine(0, "A")) + List(10_000) { LyricLine(10000L + it, "") } +
                listOf(LyricLine(30000, "B"), LyricLine(45000, "C"), LyricLine(46000, ""))
        )
        assertNull(timeline.at(2999))
        assertEquals(0f, timeline.at(3000)!!.progress, 0f)
        assertEquals(.5f, timeline.at(16_500)!!.progress, .0001f)
        assertNull(timeline.at(35000))
        assertNull(timeline.at(51000))
        assertEquals(1, timeline.rows.target(512))
        assertEquals(2, timeline.rows.target(timeline.lines.lastIndex))
        assertEquals(3, timeline.rows.size)
        assertNull(LyricTimeline(emptyList()).at(0))
    }

    @Test fun shortGapsAndCaptionOnlyRowsDoNotCreateExtraCountdowns() {
        val timeline = LyricTimeline(listOf(
            LyricLine(2999, "图形", 4900), LyricLine(5000, ""), LyricLine(7899, " ", translation = "符号"),
            LyricLine(9100, "", reading = "注音"), LyricLine(10300, "终点")
        ))
        assertNull(timeline.at(1000))
        assertNull(timeline.at(5200))
        assertEquals(listOf(0, 2, 3, 4), (0..3).map { timeline.rows.sourceAt(it, null) })
    }

    @Test fun wheelUsesOnePivotEqualAnglesAndNoInvisibleFocusableEdges() {
        val pitch = 72f
        for ((width, height) in listOf(300 to 720, 1280 to 240, 680 to 1200)) {
            val wheel = LyricWheel(width, height, pitch.toInt())
            assertEquals(0f, wheel.degrees(0f), 0f)
            assertEquals(0f, wheel.y(0f), 0f)
            assertEquals(0f, wheel.x(0f), 0f)
            assertEquals(1f, wheel.opacity(0f), 0f)
            assertTrue(wheel.canFocus(pitch))
            assertTrue(wheel.canFocus(-pitch))
            val angle = Math.toRadians(wheel.degrees(pitch).toDouble())
            val radius = (pitch + wheel.y(pitch)) / sin(angle)
            for (step in -3..3) {
                val distance = pitch * step
                assertEquals(step * wheel.degrees(pitch), wheel.degrees(distance), .001f)
                assertEquals(radius * (cos(angle * step) - 1), wheel.x(distance).toDouble(), .001)
                assertEquals(radius * sin(angle * step), (wheel.y(distance) + distance).toDouble(), .001)
                if (wheel.opacity(distance) == 0f) assertFalse(wheel.canFocus(distance))
            }
            assertFalse(wheel.canFocus(height / 2f))
            assertFalse(wheel.canFocus(Float.NaN))
        }
        assertTrue(LyricWheel(1400, 400, 72).degrees(pitch) < LyricWheel(320, 400, 72).degrees(pitch))
    }

    @Test fun touchingDoesNotStartBrowsingButHoldsItsExistingCountdown() {
        fun follow(browsing: Boolean, preview: Boolean = false) =
            lyricFollow(browsing, false, false, false, false, preview, pressing = true)
        assertEquals(LyricFollow.FOLLOW, follow(false))
        assertEquals(LyricFollow.HOLD, follow(true))
        assertEquals(LyricFollow.FOLLOW, follow(true, preview = true))
        assertEquals(LyricFollow.COUNTDOWN, lyricFollow(true, false, false, false, false))
    }

    @Test fun tallCaptionsNeverBecomeTheMinimumHeightForTheRestOfTheSong() {
        var pitch = 0
        for (height in listOf(380, 48, 64, 99, 52, 350, 101, 58)) {
            pitch = lyricPitch(pitch, height, 300)
        }
        assertEquals(99, pitch)
        assertEquals(100, lyricPitch(pitch, 100, 300))
        assertEquals(0, lyricPitch(0, 48, 143))
        assertEquals(48, lyricPitch(0, 48, 144))
    }

    @Test fun movingToTheOtherPaneOnlyMirrorsHorizontalGeometry() {
        val left = LyricWheel(340, 680, 58)
        val right = LyricWheel(340, 680, 58, mirrored = true)
        for (step in -9..9) {
            val distance = step * 58f
            assertEquals(-left.x(distance), right.x(distance), .001f)
            assertEquals(-left.degrees(distance), right.degrees(distance), .001f)
            assertEquals(left.y(distance), right.y(distance), .001f)
            assertEquals(left.opacity(distance), right.opacity(distance), .001f)
            assertEquals(left.canFocus(distance), right.canFocus(distance))
        }
    }

    @Test fun fitKeepsTouchRectanglesDisjointAndEntireVisibleRowsOnScreen() {
        for ((width, height, pitch) in listOf(
            Triple(300, 308, 48), Triple(360, 620, 54), Triple(512, 700, 92),
            Triple(840, 440, 76), Triple(1_220, 1_560, 128)
        )) {
            val inset = minOf(width * 8 / 100, 32)
            for (arc in 36..144 step 6) for (spacing in 100..150 step 5) {
                val wheel = LyricWheel(width, height, pitch, arcDegrees = arc,
                    spacingPercent = spacing, insetPx = inset)
                val n = wheel.neighbours
                assertTrue("missing wheel: $width × $height, $pitch, $arc, $spacing", n in 1..5)
                val row = pitch.toFloat()
                val angle = Math.toRadians(wheel.degrees(row).toDouble())
                val radius = (row + wheel.y(row)) / sin(angle)
                // Distance between neighbouring rays at the side closest to the pivot.
                assertTrue((radius - width / 2.0) * 2 * tan(angle / 2) >= pitch - .01)
                val outer = n * angle
                assertTrue(Math.toDegrees(2 * outer) <= arc + .01)
                assertTrue((radius + width / 2.0) * sin(outer) + pitch / 2.0 <= height / 2.0 + .01)
                assertTrue((radius - width / 2.0) * (1 - cos(outer)) +
                    pitch / 2.0 * sin(outer) <= inset * cos(outer) + .01)
                assertTrue(wheel.canFocus(n * row))
                assertFalse(wheel.canFocus((n + .25f) * row))
                assertEquals(1f, wheel.opacity((n + .125f) * row), .0001f)
                assertEquals(.84375f, wheel.opacity((n + .3625f) * row), .0001f)
                assertEquals(.15625f, wheel.opacity((n + .7875f) * row), .0001f)
                assertEquals(0f, wheel.opacity((n + 1) * row), 0f)
                assertEquals(1f, wheel.opacity(row / 2), 0f)
            }
        }
        assertEquals(0, LyricWheel(300, 144, 48).neighbours)
        assertEquals(0, LyricWheel(0, 700, 48).neighbours)
        assertEquals(0f, LyricWheel(600, 820, 58).opacity(Float.NaN), 0f)
    }

    @Test fun aCompactWheelStillRespondsToArcSpacingAndOpeningOverrides() {
        fun wheel(arc: Int, spacing: Int) = LyricWheel(300, 308, 48, arcDegrees = arc,
            spacingPercent = spacing, insetPx = 24)
        assertTrue(wheel(144, 120).degrees(48f) > wheel(36, 120).degrees(48f))
        assertTrue(wheel(54, 150).y(48f) > wheel(54, 100).y(48f))
        assertEquals(wheel(36, 100).degrees(48f), wheel(-10, 0).degrees(48f), 0f)
        assertEquals(wheel(144, 150).y(48f), wheel(1_000, 301).y(48f), 0f)
        for (mirror in listOf(false, true)) {
            assertEquals(mirror, wheelMirrored("auto", mirror))
            assertEquals(mirror, wheelMirrored("unknown", mirror))
            assertFalse(wheelMirrored("left", mirror))
            assertTrue(wheelMirrored("right", mirror))
        }
    }

    @Test fun fullScreenCountsIntroAfterCalibrationAndLimitsTheFinalMoveToTheRealTail() {
        val early = LyricTimeline(listOf(LyricLine(20_200, "A")))
        val late = LyricTimeline(listOf(LyricLine(19_800, "B")))
        assertNull(early.screenFrame(100, 500, false).interval)
        assertEquals("前奏", late.screenFrame(100, -500, false).interval?.label)
        assertEquals("前奏 · 下一句", late.timingPreview(100, -500, false)?.label)
        assertNull(late.screenFrame(100, -200, false).interval)
        val frame = early.screenFrame(19_700, 500, false)
        assertEquals(80L, early.wheelRemaining(frame, 19_700, 500, durationMs = 19_780))
        assertEquals(0L, early.wheelRemaining(frame, 19_700, 500, durationMs = 19_690))
        assertNull(early.wheelRemaining(frame, 19_700, 500))
        assertEquals(49, WheelPace.OLD.duration(early.wheelRemaining(frame, 19_700, 500, 19_780)))
    }

    @Test fun desktopPacesShortenForDenseChangesBreaksAndCalibratedSpeech() {
        assertEquals(450, WheelPace.from("old").duration(null))
        assertEquals(440, WheelPace.from("soft").duration(2_000))
        assertEquals(320, WheelPace.from("brisk").duration(2_000))
        assertEquals(WheelPace.BRISK, WheelPace.from("unknown"))
        assertEquals(3, WheelPace.entries.map { it.y1 }.toSet().size)
        val timeline = LyricTimeline(listOf(
            LyricLine(4_000, "图形 A"), LyricLine(4_200, "图形 B", 4_500),
            LyricLine(5_000, ""), LyricLine(5_500, ""), LyricLine(29_000, "图形 C")
        ))
        fun remaining(time: Long) = timeline.wheelRemaining(timeline.screenFrame(time, 100, true), time, 100)
        assertEquals(200L, remaining(3_700))
        assertEquals(200L, remaining(3_900))
        assertEquals(300L, remaining(4_100))
        assertEquals(24_500L, remaining(4_400))
        assertEquals(50L, remaining(28_850))
        assertNull(remaining(28_900))
        for (pace in WheelPace.entries) {
            assertEquals(124, pace.duration(remaining(3_900)))
            assertEquals(31, pace.duration(remaining(28_850)))
            assertEquals(0, pace.duration(-20))
        }
    }
}
