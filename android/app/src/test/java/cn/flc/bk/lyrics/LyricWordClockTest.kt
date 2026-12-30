package cn.flc.bk.lyrics

import androidx.compose.runtime.mutableLongStateOf
import org.junit.Assert.*
import org.junit.Test

class LyricWordClockTest {
    @Test fun onlyImminentTimedRowsCanBorrowTheWordClockAcrossAnEmptyMarker() {
        val short = LyricLine(1_020, "方格", words = listOf(LyricWord(0, 2, 1_020, 1_070)), krc = true)
        val timeline = LyricTimeline(listOf(LyricLine(800, "样本"), LyricLine(1_010, ""), short,
            LyricLine(1_110, "普通行"), short.copy(startMs = 1_120, words = listOf(LyricWord(0, 2, 3_000, 3_100)))))
        for (offset in listOf(-500, 0, 500)) {
            val coarse = 1_000L - offset
            val index = timeline.activeIndex(coarse, offset)
            assertEquals(0, index)
            assertNull(timeline.upcomingWord(index, coarse - 150, offset))
            assertEquals(2, timeline.upcomingWord(index, coarse, offset))
            assertEquals(2, timeline.upcomingWord(1, coarse + 11, offset))
            assertNull(timeline.upcomingWord(2, coarse + 50, offset))
            assertNull(timeline.upcomingWord(3, coarse + 111, offset))
            assertNull(timeline.upcomingWord(4, coarse + 999, offset))
            assertEquals(0, LyricTimeline(listOf(short)).upcomingWord(-1, coarse, offset))
        }
        assertNull(LyricTimeline(emptyList()).upcomingWord(-1, 0L, 0))
        val enhanced = parseLyrics("[00:01.02]方格<00:01.07>")
        assertEquals(short.words, enhanced.lines.single().words)
        assertNull(enhanced.upcomingWord(-1, 1000, 0))
        assertFalse(enhanced.lines.single().needsKrcClock(1000))
        assertTrue(short.needsKrcClock(1000))
        assertFalse(short.needsKrcClock(1070))
    }

    @Test fun aShortTokenCanFillBetweenUnchangedGlobalTicksWithEitherOffset() {
        val line = LyricLine(900, "方格", words = listOf(LyricWord(0, 1, 1_020, 1_070),
            LyricWord(1, 2, 1_070, 1_100)))
        for (offset in listOf(-500, 0, 500)) {
            val time = mutableLongStateOf(1_000L - offset)
            val frame = WordTime(time)
            assertNull(line.wordAt(frame.longValue + offset))
            frame.update(1_045L - offset)
            val ms = frame.longValue + offset
            val token = checkNotNull(line.wordAt(ms))
            assertEquals(0, token.from)
            assertEquals(.5f, token.progress(ms), 0f)
            frame.update(1_085L - offset)
            assertEquals(1, line.wordAt(frame.longValue + offset)?.from)
            assertEquals(1_000L - offset, time.longValue)
        }
    }

    @Test fun missingFramesNeverInventTimeAndResetRejoinsTheConfirmedSample() {
        val time = mutableLongStateOf(100L)
        val frame = WordTime(time)
        frame.update(null)
        assertEquals(100L, frame.longValue)
        frame.update(145L)
        frame.update(-1L)
        frame.update(null)
        assertEquals(145L, frame.longValue)
        frame.update(0L)
        assertEquals(0L, frame.longValue)
        time.longValue = 42L
        frame.reset()
        assertEquals(42L, frame.longValue)
        time.longValue = 3_021L
        assertEquals(3_021L, frame.longValue)
        assertEquals(3_021L, WordTime(time).longValue)
    }

    @Test fun aReadBeforeExitRecompositionCannotReplaceTheLastDrawnTime() {
        val time = mutableLongStateOf(1_000L)
        val frame = WordTime(time)
        frame.update(1_080L)
        frame.markPainted(frame.longValue)
        frame.update(1_025L)
        assertEquals(1_025L, frame.longValue)
        val closing = frame.freeze()
        assertEquals(1_080L, closing.longValue)
        time.longValue = 1_500L
        frame.reset()
        assertEquals(1_080L, closing.longValue)
        assertEquals(1_500L, frame.freeze().longValue)
    }
}
