package cn.flc.bk.lyrics

import org.junit.Assert.*
import org.junit.Test

class LyricTimingTest {
    @Test fun desktopGridClampsSnapsAndExplainsBothDirections() {
        for (step in -10..10) {
            val exact = step * 50
            assertEquals(exact, lyricTimingStep(exact - 24.9f))
            assertEquals(exact, lyricTimingStep(exact + 24.9f))
        }
        assertEquals(-500, lyricTimingStep(-950f))
        assertEquals(500, lyricTimingStep(1000f))
        assertEquals("延后 500 ms", timingLabel(-500))
        assertEquals("同步 0 ms", timingLabel(0))
        assertEquals("提前 50 ms", timingLabel(50))
        assertEquals("00:00.000", timingClock(0))
        assertEquals("103:04.005", timingClock(6_184_005))
    }

    @Test fun samePausedPositionPreviewsBothSidesOfBoundaryWithoutMovingTheTimeline() {
        val timeline = parseLyrics("[offset:100]\n[00:00.100]甲\n[2100,1000]<0,50>乙<50,950>丙")
        val saved = LyricSettings(offset = -50)
        val first = timeline.timingPreview(1950, saved.offset, true)!!
        val next = timeline.timingPreview(1950, 50, true)!!
        assertEquals("甲", first.line.text)
        assertEquals("乙丙", next.line.text)
        assertEquals(1950L, next.line.seekMs(50))
        assertEquals(0, next.word!!.from)
        assertEquals(1, timeline.timingPreview(1950, 100, true)!!.word!!.from)
        assertNull(timeline.timingPreview(1950, 100, false)!!.word)
        assertTrue(timeline.timingPreview(1950, 100, false)!!.current)
        assertEquals(first, timeline.timingPreview(1950, saved.offset, true))
        assertEquals(2000L, next.line.startMs)
        assertEquals(0, timeline.floatingFrame(1950, saved).index)
        assertEquals(1, timeline.floatingFrame(1950, saved.copy(offset = 50)).index)
    }

    @Test fun enhancedLrcKeepsItsLineAndCalibrationButHasNoFullScreenWord() {
        val text = "[offset:100]\n[00:00.100]甲\n[00:02.100]乙<00:02.150>丙"
        val timeline = parseLyrics(text)
        assertEquals(2, timeline.lines.last().words.size)
        for (offset in listOf(50, 100)) {
            val current = timeline.timingPreview(1950, offset, true)!!
            assertEquals("乙丙", current.line.text)
            assertTrue(current.current)
            assertNull(current.word)
        }
        val preview = LyricVersionPreview.edited("样例", "", text)
        assertEquals("共 2 句", preview.summary)
        assertEquals("00:02.000", preview.piece(1).heading)
    }

    @Test fun previewSkipsEmptyLabelsAndNeverInventsAnEndingOrATrailingLine() {
        val timeline = LyricTimeline(listOf(
            LyricLine(23800, "一", 24250), LyricLine(24500, ""), LyricLine(26000, ""),
            LyricLine(48200, "二"), LyricLine(49100, "")
        ))
        val intro = timeline.timingPreview(0, 100, true)!!
        assertEquals("前奏 · 下一句", intro.label)
        assertFalse(intro.current)
        assertEquals("00:23.700", timingClock(intro.line.seekMs(100)))
        val gap = timeline.timingPreview(25000, -500, true)!!
        assertEquals("间奏 · 下一句", gap.label)
        assertFalse(gap.current)
        assertEquals("二", gap.line.text)
        assertNull(gap.word)
        assertEquals("当前句", timeline.timingPreview(48700, -500, true)!!.label)
        assertNull(timeline.timingPreview(49100, 0, true))
        assertNull(LyricTimeline(emptyList()).timingPreview(0, 0, true))
        assertNull(LyricTimeline(listOf(LyricLine(0, ""))).timingPreview(0, 0, false))
    }
}
