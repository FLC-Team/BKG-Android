package cn.flc.bk.lyrics

import org.junit.Assert.*
import org.junit.Test

class FloatingWordBrushTest {
    @Test fun measuredWidthsChooseTheRunAndItsReadingEdgeEvenAfterAReverseSeek() {
        val runs = FloatingWordRuns(listOf(
            LyricFragment(2, 6, 20f, 30f, false),
            LyricFragment(6, 7, 30f, 50f, true),
            LyricFragment(7, 9, 0f, 10f, false)
        ))
        fun checkAt(fraction: Float, completed: Int, edge: Float) {
            val fill = checkNotNull(runs.at(fraction))
            assertEquals(completed, fill.completed)
            assertEquals(edge, fill.edge, .001f)
        }
        checkAt(0f, 2, 20f)
        checkAt(.125f, 2, 25f)
        checkAt(.25f, 6, 50f)
        checkAt(.5f, 6, 40f)
        checkAt(.75f, 7, 0f)
        checkAt(1.4f, 9, 10f)
        checkAt(.625f, 6, 35f)
        checkAt(-1f, 2, 20f)
        checkAt(Float.NaN, 2, 20f)
        assertNull(FloatingWordRuns(emptyList()).at(.5f))
    }

    @Test fun boundariesRejectCaptionsEmptyRangesAndSplitSurrogatePairs() {
        val primary = "甲\uD840\uDC00乙"
        val full = primary + "\n合成译注"
        fun valid(from: Int, until: Int) = LyricWord(from, until, 0, 10).withinPrimary(full, primary.length)
        assertTrue(valid(0, primary.length))
        assertTrue(valid(1, 3))
        assertFalse(valid(-1, 1))
        assertFalse(valid(1, 1))
        assertFalse(valid(2, 3))
        assertFalse(valid(1, 2))
        assertFalse(valid(0, full.length))
        assertFalse(valid(0, Int.MAX_VALUE))
    }

    @Test fun aManualPageOnlyChangesWhenTheBrushEntersOrCrossesItInEitherDirection() {
        val runs = FloatingWordRuns(List(8) { row ->
            LyricFragment(row * 4, row * 4 + 4, 0f, 80f, row % 2 == 1)
        })
        fun page(at: Float) = checkNotNull(runs.at(at)).pageInk(8, 16)
        assertEquals(FloatingPageInk.PENDING, page(0f))
        assertEquals(FloatingPageInk.PENDING, page(.24f))
        assertEquals(FloatingPageInk.MIXED, page(.25f))
        assertEquals(FloatingPageInk.MIXED, page(.49f))
        assertEquals(FloatingPageInk.ACTIVE, page(.5f))
        assertEquals(FloatingPageInk.ACTIVE, page(1f))
        assertEquals(FloatingPageInk.PENDING, page(.1f))
        assertEquals(FloatingPageInk.MIXED, page(.3f))
    }

    @Test fun simultaneousVoicesKeepIndependentEdgesEvenAcrossWrapsCaptionsAndReverseSeeks() {
        val lead = LyricWord(0, 1, 1000, 2000)
        val second = LyricWord(1, 3, 1000, 1400)
        val accent = LyricWord(3, 4, 1100, 1100)
        val text = "甲乙丙丁\n译注"
        val group = OverlappingWords(listOf(lead, second, accent))
        val first = FloatingWordRuns(listOf(LyricFragment(0, 1, 0f, 80f, false)))
        val wrapped = FloatingWordRuns(listOf(
            LyricFragment(1, 2, 80f, 100f, false), LyricFragment(2, 3, 0f, 60f, true)
        ))
        val solid = mutableListOf<IntRange>()
        val moving = mutableListOf<LyricFill>()
        fun page(ms: Long, start: Int, end: Int) {
            solid.clear()
            moving.clear()
            group.paintFloatingPage(ms, text, 4, start, end, locate = { word, part ->
                assertTrue(word.from < end && word.until > start)
                if (word == lead) first.at(part) else wrapped.at(part)
            }, completed = { from, limit -> solid += from until limit }, partial = { moving += it })
        }
        page(1050, 0, 2)
        assertTrue(solid.isEmpty())
        assertEquals(listOf(4f, 90f), moving.map { it.edge })
        page(1200, 0, 2)
        assertEquals(listOf(1..1), solid)
        assertEquals(16f, moving.single().edge, .001f)
        page(1200, 2, text.length)
        assertEquals(listOf(3..3), solid)
        assertEquals(40f, moving.single().clipLeft, .001f)
        assertEquals(60f, moving.single().clipRight, .001f)
        page(1500, 0, text.length)
        assertEquals(listOf(1..3), solid)
        assertEquals(40f, moving.single().edge, .001f)
        page(2000, 0, text.length)
        assertEquals(listOf(0..3), solid)
        assertTrue(moving.isEmpty())
        page(1050, 0, 2)
        assertTrue(solid.isEmpty())
        assertEquals(listOf(4f, 90f), moving.map { it.edge })
        page(1300, 4, text.length)
        assertTrue(solid.isEmpty() && moving.isEmpty())
    }

    @Test fun pinnedPageFollowsAnOlderVoiceAndSkipsChangesOnOtherPages() {
        val words = listOf(LyricWord(0, 2, 1000, 2000), LyricWord(2, 4, 1000, 1200),
            LyricWord(4, 5, 1400, 1400))
        assertTrue(words.changesFloatingPage(0, 2, 1300, 1500))
        assertFalse(words.changesFloatingPage(2, 4, 1300, 1500))
        assertTrue(words.changesFloatingPage(2, 4, 1500, 1100))
        assertTrue(words.changesFloatingPage(4, 5, 1300, 1500))
        assertFalse(words.changesFloatingPage(5, 10, 1500, 1100))
    }

    @Test fun anEndedTokenKeepsItsFullInkButNotAnActiveWordInTheGap() {
        val first = LyricWord(0, 1, 1_000, 1_200)
        val last = LyricWord(1, 2, 1_800, 1_800)
        val timeline = LyricTimeline(listOf(LyricLine(900, "甲乙", words = listOf(first, last), krc = true),
            LyricLine(2_000, "示例")))
        val settings = LyricSettings(highlightWords = true)
        fun at(ms: Long) = timeline.floatingStep(ms, settings)
        assertNull(at(990).started)
        assertSame(first, at(1_100).word)
        assertNull(at(1_200).word)
        assertSame(first, at(1_790).started)
        assertEquals(1f, checkNotNull(at(1_790).started).progress(1_790), 0f)
        assertSame(last, at(1_800).started)
        assertNull(at(2_000).started)
        assertNull(timeline.floatingStep(1_100, settings.copy(highlightWords = false)).started)
    }
}
