package cn.flc.bk.lyrics

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class LyricDisplayTest {
    @Test fun repeatedTimestampsInspectAndConvertTheirSharedLongTextOnce() {
        val raw = parseLyrics(buildString {
            repeat(32) { append("[00:00.").append(it.toString().padStart(3, '0')).append(']') }
            append("漢".repeat(8192))
        })
        var checks = 0
        var conversions = 0
        val display = raw.displayCopy(checkActive = { checks++ }) {
            conversions++
            it.replace('漢', '汉')
        }
        assertEquals(1, conversions)
        assertTrue(checks < raw.lines.size * 3)
        assertEquals((0L..31L).toList(), display.lines.map { it.startMs })
        assertSame(display.lines.first().text, display.lines.last().text)
        assertEquals('汉', display.lines.last().text.first())
        assertEquals('漢', raw.lines.first().text.first())
    }

    @Test fun cancellationIsCheckedInsideTheLanguageScanBeforeConversion() {
        val raw = LyricTimeline(listOf(LyricLine(0, "漢".repeat(8192))))
        var checks = 0
        assertThrows(CancellationException::class.java) {
            raw.displayCopy(checkActive = {
                if (++checks == 4) throw CancellationException("retired")
            }) { error("conversion should not start") }
        }
    }

    @Test fun kanaOrHangulProtectsTheWholeOriginalIncludingHanOnlyAndMixedLanguageRows() {
        for (sample in listOf("漢字かな", "カタカナ", "ｶﾅ", "한글漢字", "한", "測試 ABC 甲 가")) {
            val raw = LyricTimeline(listOf(
                LyricLine(120, sample, translation = "漢字", reading = "漢字 ABC"),
                LyricLine(430, "漢字", words = listOf(LyricWord(0, 2, 430, 930)), translation = "漢字テスト"),
                LyricLine(980, "漢字 ABC", translation = "漢字 한글")
            ))
            val display = raw.displayCopy { it.replace("漢字", "汉字") }
            assertEquals(raw.lines.map { it.text }, display.lines.map { it.text })
            assertEquals(listOf("汉字", "漢字テスト", "漢字 한글"), display.lines.map { it.translation })
            assertEquals("漢字 ABC", display.lines.first().reading)
            assertSame(raw.lines[1].words, display.lines[1].words)
            assertEquals("漢字", raw.lines.first().translation)
        }
    }

    @Test fun foreignAnnotationsDoNotPreventChineseOriginalsOrSeparateTranslationsFromConverting() {
        val raw = LyricTimeline(listOf(
            LyricLine(0, "汉语 ABC", translation = "汉语とかな", reading = "한글 汉语"),
            LyricLine(60, "汉语", translation = "한글 汉语"),
            LyricLine(120, "汉语", translation = "ABC 汉语")
        ))
        val converted = raw.displayCopy { it.replace("汉语", "漢語") }
        assertEquals(listOf("漢語 ABC", "漢語", "漢語"), converted.lines.map { it.text })
        assertEquals(listOf("汉语とかな", "한글 汉语", "ABC 漢語"), converted.lines.map { it.translation })
        assertEquals("한글 汉语", converted.lines.first().reading)
        assertEquals("汉语 ABC", raw.lines.first().text)
    }

    @Test fun phraseConversionKeepsRawKrcTranslationsReadingsAndOffsetIndependent() {
        val raw = parseLyrics("""[offset:170]
            [language:{"content":[{"type":0,"lyricContent":[["hòu","tái"]]},{"type":1,"lyricContent":[["汉语"]]}]}]
            [1200,1800]<0,300>后<300,400>台 <700,500>🌙""".trimIndent())
        val display = raw.displayCopy { it.replace("后台", "後臺").replace("汉语", "漢語") }
        val line = display.lines.single()
        assertEquals("後臺 🌙", line.text)
        assertEquals("漢語", line.translation)
        assertEquals("hòu tái", line.reading)
        assertEquals("后台 🌙", raw.lines.single().text)
        assertEquals("汉语", raw.lines.single().translation)
        assertEquals(raw.lines.single().words, line.words)
        assertEquals(530L, line.seekMs(500))
        assertEquals(raw.activeIndex(1100, -135), display.activeIndex(1100, -135))
        assertEquals(raw.lines.single().endMs, line.endMs)
    }

    @Test fun changedUtf16WidthPreservesWordBoundariesAndTiming() {
        val source = parseLyrics("[2000,1000]<0,200>甲<200,300>乙🌙<500,500>丙")
        val converted = source.displayCopy { it.replace("甲", "𠀀") }.lines.single()
        assertEquals("𠀀乙🌙丙", converted.text)
        assertEquals(listOf("𠀀", "乙🌙", "丙"), converted.words.map { converted.text.substring(it.from, it.until) })
        assertEquals(2, converted.words[1].from)
        assertEquals(5, converted.words[1].until)
        assertEquals(.5f, converted.words[1].progress(2350), 0f)
        assertEquals(1, source.lines.single().words[1].from)
    }

    @Test fun aPhraseChangingCodePointCountUsesIndependentTimedSpans() {
        val source = parseLyrics("[100,600]<0,200>甲<200,200>é <400,200>乙")
        val line = source.displayCopy { it.replace("甲", "兩字").replace("乙", "🌙") }.lines.single()
        assertEquals("兩字é 🌙", line.text)
        assertEquals(listOf("兩字", "é ", "🌙"), line.words.map { line.text.substring(it.from, it.until) })
        assertEquals(listOf(100L, 300L, 500L), line.words.map { it.startMs })
    }

    @Test fun repeatedRowsAndBlankIntervalsRemainSeekableAfterConversion() {
        val source = parseLyrics("[00:01][00:08]漢語\n[00:03]\n[00:08]译文")
        val display = source.displayCopy { it.replace("漢語", "汉语") }
        assertEquals(listOf("汉语", "", "汉语"), display.lines.map { it.text })
        assertEquals("译文", display.lines.last().translation)
        assertEquals(source.breakProgress(5_000, 1, 0), display.breakProgress(5_000, 1, 0))
        assertEquals(source, source.displayCopy { "" })
    }

    @Test fun missingOrUnsafeWordRangesCannotSplitASurrogatePair() {
        val malformed = LyricLine(0, "🌙甲", words = listOf(LyricWord(0, 1, 0, 40)))
        val timeline = LyricTimeline(listOf(malformed))
        assertEquals(timeline, timeline.displayCopy { it.replace("甲", "乙") })
    }
}
