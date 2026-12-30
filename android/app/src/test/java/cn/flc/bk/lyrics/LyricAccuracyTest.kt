package cn.flc.bk.lyrics

import java.nio.charset.Charset
import org.junit.Assert.*
import org.junit.Test

/** Fictional labels for timing, layout and local text round trips. */
class LyricAccuracyTest {
    @Test fun absoluteWordBoundariesShiftWithEveryRepeatedLineAndFileOffset() {
        val timeline = parseLyrics("[offset:100]\n" +
            "[00:01][00:06]<00:01.20>甲 <00:01.800>乙🌙<00:02.1>\n[00:01][00:06]两格")
        assertEquals(2, timeline.lines.size)
        val (first, repeat) = timeline.lines
        assertEquals("甲 乙🌙", first.text)
        assertEquals("两格", first.translation)
        assertEquals("两格", repeat.translation)
        assertEquals(900L, first.startMs)
        assertEquals(2000L, first.endMs)
        assertEquals(7000L, repeat.endMs)
        assertEquals(LyricWord(0, 2, 1100, 1700), first.words[0])
        assertEquals(LyricWord(2, 5, 6700, 7000), repeat.words.last())
        assertNull(first.wordAt(1099))
        assertEquals(.5f, first.wordAt(1400)!!.progress(1400), 0f)
        assertEquals(first.words[1], first.wordAt(1700))
        assertEquals(6400L, repeat.seekMs(-500))
        assertNull(timeline.breakProgress(3450, 0, 500))
    }

    @Test fun finalTokenWithoutEndHasARealStartAndNoInventedInterval() {
        val timeline = parseLyrics("[00:01]甲<00:01.50>乙 <标记>\n[00:08]下一格")
        val line = timeline.lines.first()
        assertEquals("甲乙 <标记>", line.text)
        assertEquals(1500L, line.words.first().endMs)
        assertEquals(1500L, line.words.last().startMs)
        assertEquals(1f, line.words.last().progress(1500), 0f)
        assertNull(line.endMs)
        assertNull(timeline.breakProgress(5000, 0, 0))
        assertTrue(timeline.lines.last().words.isEmpty())
    }

    @Test fun malformedOrderDegradesToLineHighlightAndLiteralPunctuationSurvives() {
        val result = parseLyrics("[00:01]<00:01.50>甲<00:01.20>乙!\n" +
            "[3000,1500]<500,100,0>丙<200,100>丁\n[6000,900]普通文本")
        assertEquals(listOf("甲乙!", "丙丁", "普通文本"), result.lines.map { it.text })
        assertTrue(result.lines.all { it.words.isEmpty() })
        assertTrue(parseLyrics("[00:01]<00:01.1><00:01.2>").lines.isEmpty())
    }

    @Test fun unknownRowDurationNeverHidesALineBehindAnInstrumentalBreak() {
        val timeline = parseLyrics("[1000,0]方块\n[6000,0]<0,400>圆点\n[00:32]三角")
        assertNull(timeline.breakProgress(2500, 0, 0))
        assertEquals(FloatingFrame(0), timeline.floatingFrame(2500, LyricSettings()))
        assertEquals(.5f, timeline.breakProgress(19200, 1, 0)!!, 0f)
    }

    @Test fun noClockTickCanAdvanceAPausedOrRewoundFrame() {
        val timeline = parseLyrics("[4000,5800]<0,500>甲<500,500>乙\n[00:30]下一格")
        val settings = LyricSettings(offset = 200)
        assertEquals(FloatingFrame(-1), timeline.floatingFrame(3000, settings))
        assertEquals(FloatingFrame(0, 0), timeline.floatingFrame(3800, settings))
        repeat(5) { assertEquals(FloatingFrame(0, 1), timeline.floatingFrame(4510, settings)) }
        assertEquals(FloatingFrame(-1), timeline.floatingFrame(4800, settings))
        assertEquals(.5f, timeline.breakProgress(17300, 0, 200)!!, 0f)
        assertEquals(FloatingFrame(1, 0), timeline.floatingFrame(29800, settings))
        assertEquals(FloatingFrame(0, 0), timeline.floatingFrame(4040, settings))
        assertEquals(FloatingFrame(0, 0), timeline.floatingFrame(4510, settings.copy(highlightWords = false)))
    }

    @Test fun wrappedWordsFillOnlyOnePartialVisualLineInItsReadingDirection() {
        val parts = listOf(LyricFragment(0, 2, 20f, 80f, false), LyricFragment(2, 5, 30f, 70f, true))
        val first = parts.fillAt(.3f)!!
        assertEquals(0, first.completed)
        assertEquals(50f, first.edge, .001f)
        val next = parts.fillAt(.6f)!!
        assertEquals(2, next.completed)
        assertEquals(70f, next.edge, .001f)
        assertEquals(50f, parts.fillAt(.8f)!!.edge, .001f)
        assertEquals(5, parts.fillAt(1f)!!.completed)
        assertEquals(0, parts.fillAt(.01f)!!.completed)
        assertTrue(listOf(LyricFragment(0, 2, 0f, 0f, false)).fillAt(0f)!!.edge.isFinite())
    }

    @Test fun oversizedRowsRevealTheCurrentPartWithoutClippingTheFirstAndLastSections() {
        assertEquals(50, lyricAnchor(100, 180, null))
        assertEquals(60, lyricAnchor(480, 120, null))
        assertEquals(60, lyricAnchor(480, 120, 10))
        assertEquals(207, lyricAnchor(480, 120, 207))
        assertEquals(420, lyricAnchor(480, 120, 470))
    }

    @Test fun togglingCaptionsDoesNotChangeOriginalTextOrPositions() {
        val line = parseLyrics("""[language:{"content":[{"type":0,"lyricContent":[["jia","yi"]]},{"type":1,"lyricContent":[["two"]]}]}]
            [00:01]<00:01>甲<00:02>乙<00:03>""").lines.single()
        val dual = LyricSettings(reading = true, translation = true)
        assertEquals(listOf("jia yi", "two"), line.captions(dual))
        assertEquals(listOf("jia yi"), line.captions(dual.copy(translation = false)))
        assertEquals(listOf("two"), line.captions(dual.copy(reading = false)))
        assertTrue(line.captions(dual.copy(reading = false, translation = false)).isEmpty())
        assertEquals("甲乙", line.text)
        assertEquals(2, line.words.size)
    }

    @Test fun decodedKrcAndEnhancedLrcImportWithoutRewritingSource() {
        val a = "[1200,1500]<20,380,0>方<400,500>块"
        val b = "[00:01.2]<00:01.22>方<00:01.6>块<00:02.1>"
        val book = LyricBook("demo", false)
        for (source in listOf(a, b)) {
            val input = source.toByteArray(Charset.forName("GB18030")).inputStream()
            val copy = book.add("样本", readLyricFile(input).second).versions.single()
            assertEquals(source, copy.text())
            val rendered = parseLyrics(copy.text()).lines.single()
            assertEquals("方块", rendered.text)
            assertEquals(listOf(1220L, 1600L), rendered.words.map { it.startMs })
        }
    }

    @Test fun pathologicalRepeatTagsAreRejectedBeforeTokenExpansion() {
        val text = "[00:01]".repeat(600) + "<00:01>点".repeat(600)
        assertThrows(LyricProblem::class.java) { LyricBook("demo", false).add("示例", text) }
    }
}
