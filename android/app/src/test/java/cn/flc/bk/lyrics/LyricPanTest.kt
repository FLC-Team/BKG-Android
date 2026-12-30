package cn.flc.bk.lyrics

import org.junit.Assert.*
import org.junit.Test

class LyricPanTest {
    @Test fun quickPhraseFollowsPaintedEdgeThenHoldsAcrossRestAndReverseSeek() {
        val pan = LyricPan(-120f, 1000f, 200f, false)
        val first = LyricWord(0, 1, 1200, 1600)
        val next = LyricWord(1, 2, 4700, 5000)
        val line = LyricLine(1000, "AB", words = listOf(first, next))
        val parts = listOf(LyricFragment(0, 1, -120f, 580f, false),
            LyricFragment(1, 2, 580f, 880f, false))
        fun scroll(ms: Long): Float {
            val word = line.lastPaintedWord(ms)
            val edge = if (word == null) pan.origin else LyricFill(parts[word.from], word.progress(ms)).edge
            return pan.translation(ms, 1000, 5000, true, edge)
        }
        assertEquals(120f, scroll(1200), .001f)
        val middle = scroll(1400)
        assertEquals(120f - 800f * (350f - 50f) / 900f, middle, .001f)
        val rest = scroll(1600)
        assertEquals(120f - 800f * (700f - 50f) / 900f, rest, .001f)
        assertTrue(580f + rest in 50f..150f)
        assertEquals(rest, scroll(3900), 0f)
        assertSame(first, line.lastPaintedWord(4700))
        assertEquals(rest, scroll(4700), 0f)
        assertEquals(-680f, scroll(5000), .001f)
        assertEquals(middle, scroll(1400), 0f)
        assertNull(line.lastPaintedWord(1200))
        assertEquals(120f, scroll(1000), 0f)
    }

    @Test fun measuredInkUsesPhysicalCoordinatesWithMirroredRtlAndMargins() {
        val ltr = LyricPan(40f, 500f, 200f, false)
        val rtl = LyricPan(-340f, 500f, 200f, true)
        for (distance in listOf(0f, 49f, 50f, 175f, 320f, 450f, 500f)) {
            val left = ltr.origin + distance
            val right = rtl.origin - distance
            val a = left + ltr.translation(300, 0, 1000, true, left)
            val b = right + rtl.translation(300, 0, 1000, true, right)
            assertEquals(200f, a + b, .001f)
            if (distance in 50f..450f) assertTrue(a in 50f..150f)
        }
        assertEquals(-40f, ltr.translation(900, 0, 1000, true, 90f), .001f)
        assertEquals(-340f, ltr.translation(100, 0, 1000, true, 490f), .001f)
        assertEquals(-190f, ltr.translation(500, 0, 1000, true, Float.NaN), .001f)
        assertEquals(-40f, ltr.translation(100, 0, 1000, false, 490f), .001f)
    }

    @Test fun simultaneousVoicesFollowLastVisibleGlyphEvenWhenEarlierVoiceIsHeld() {
        val first = LyricWord(0, 1, 1000, 2000)
        val second = LyricWord(1, 2, 1400, 1600)
        val marker = LyricWord(2, 3, 1700, 1700)
        val group = OverlappingWords(listOf(first, second, marker))
        fun last(ms: Long) = group.paint(ms, completed = { _, _ -> }, partial = { _, _ -> })
        assertNull(last(1000))
        assertSame(first, last(1400))
        assertSame(second, last(1500))
        assertSame(second, last(1650))
        assertSame(marker, last(1700))
        assertSame(marker, last(2000))
        assertSame(first, last(1250))
        val plain = LyricLine(1000, "BC", words = listOf(second, marker))
        assertSame(second, plain.lastPaintedWord(1699))
        assertSame(marker, plain.lastPaintedWord(1700))
    }

    @Test fun partialInkUsesBothFragmentEdgesBeforeTheViewportMoves() {
        val rtl = LyricPan(0f, 500f, 200f, true)
        val x = rtl.translation(0, 0, 1000, true)
        val right = listOf(LyricFragment(0, 2, 450f, 500f, true)).fillAt(.5f)!!
        assertEquals(175f, right.clipLeft + x, .001f)
        assertEquals(200f, right.clipRight + x, .001f)

        val ltr = LyricPan(-150f, 500f, 200f, false)
        val shift = ltr.translation(0, 0, 1000, true)
        val left = listOf(LyricFragment(0, 2, -150f, -100f, false)).fillAt(.5f)!!
        assertEquals(0f, left.clipLeft + shift, .001f)
        assertEquals(25f, left.clipRight + shift, .001f)
    }

    @Test fun viewportFollowsTimeAndCanSeekBackWithoutChangingAlignmentOfShortLines() {
        val long = LyricPan(12f, 500f, 200f, false)
        assertEquals(-12f, long.translation(0, 100, 1100, true), 0f)
        assertEquals(-312f, long.translation(2000, 100, 1100, true), 0f)
        assertEquals(-162f, long.translation(600, 100, 1100, true), 0f)
        assertEquals(-12f, long.translation(600, 100, 100, true), 0f)
        val short = LyricPan(45f, 110f, 200f, true)
        assertFalse(short.scrolls)
        assertEquals(0f, short.translation(600, 100, 1100, true), 0f)
        assertFalse(LyricPan(0f, 200f, 200f, false).scrolls)
    }

    @Test fun rtlStartsAtRightAndReducedMotionRevealsEachPageIncludingTheTail() {
        val long = LyricPan(0f, 501f, 200f, true)
        assertEquals(-301f, long.translation(100, 100, 1100, true), .001f)
        assertEquals(0f, long.translation(1100, 100, 1100, true), .001f)
        assertEquals(-301f, long.translation(420, 100, 1100, false), .001f)
        assertEquals(-150.5f, long.translation(600, 100, 1100, false), .001f)
        assertEquals(0f, long.translation(910, 100, 1100, false), .001f)
    }

    @Test fun progressStopsAtTheLastWordOrNextLineWhicheverComesFirst() {
        val row = LyricLine(100, "A", endMs = 5000, words = listOf(LyricWord(0, 1, 120, 1200)), krc = true)
        assertEquals(1200L, LyricTimeline(listOf(row)).panEnd(0))
        assertEquals(800L, LyricTimeline(listOf(row, LyricLine(800, "B"))).panEnd(0))
        assertEquals(4000L, LyricTimeline(listOf(LyricLine(1000, "B"))).panEnd(0))
        assertEquals(4000L, parseLyrics("[00:01]甲\n[00:28]乙").panEnd(0))
        assertEquals(6500L, parseLyrics("[00:01]甲").panEnd(0, durationMs = 6500L))
        assertEquals(6000L, parseLyrics("[00:01]甲<00:01.100>乙\n[00:06]丙").panEnd(0))
    }
}
