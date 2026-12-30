package cn.flc.bk.lyrics

import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Synthetic text only. The two clocks must include the same gaps and exact endpoints. */
class TimedGraphemeTest {
    @Test fun repeatedRowWithMoreOnsetsCanStillUseTheOtherCopiesExplicitEnd() {
        val complete = "[00:01]甲乙<00:02>"
        val detailed = "[00:01]甲<00:01.5>乙"
        for (rows in listOf("$complete\n$detailed", "$detailed\n$complete")) {
            val timeline = parseLyrics("$rows\n[00:27]尾")
            val first = timeline.lines.first()
            assertEquals(2000L, first.endMs)
            assertEquals(listOf(1500L, 2000L), first.words.map { it.endMs })
            assertEquals(2000L, timeline.rows.interval(3000, 0, 0)?.startMs)
        }
        val conflict = parseLyrics("[00:01]甲乙<00:01.4>\n$detailed").lines.single()
        assertNull(conflict.endMs)
        assertEquals(1500L, conflict.words.last().endMs)
    }

    @Test fun spacesRemainInsideTheOriginalWordWithoutExtraBeats() = runBlocking {
        val source = parseLyrics("[1000,2000]<0,500>甲<500,1000>  乙丙")
        val line = LyricDisplay(source).render("original", showProfanity = true).lines.single()
        assertEquals(listOf("甲", "  乙丙"), line.words.map { line.text.substring(it.from, it.until) })
        assertEquals(listOf(1000L, 1500L), line.words.map { it.startMs })
        assertEquals(.5f, line.words.last().progress(2000), 0f)
        assertEquals(2500L, line.sungUntilMs)
    }

    @Test fun richerRepeatedRowWinsInEitherOrderWithoutDroppingCaptionsOrOffset() {
        val plain = "[00:01]甲乙"
        val enhanced = "[00:01]<00:01.100>甲<00:01.500>乙<00:02>"
        for (text in listOf("$plain\n$enhanced", "$enhanced\n$plain", "$plain\n[00:01]AB\n$enhanced")) {
            val lines = parseLyrics("[offset:100]\n$text\n[00:01]AB\n[00:26]尾")
            assertEquals(2, lines.lines.size)
            val first = lines.lines.first()
            assertEquals("甲乙", first.text)
            assertEquals("AB", first.translation)
            assertEquals(900L, first.startMs)
            assertEquals(1900L, first.endMs)
            assertEquals(listOf(1000L, 1400L), first.words.map { it.startMs })
            assertEquals(1900L, lines.rows.interval(2500, 0, 0)?.startMs)
        }
    }

    @Test fun supplementalMetadataOverridesOnlyPopulatedRowsInOriginalFileOrder() {
        val tags = """{"content":[{"type":1,"lyricContent":[["后"],[],["末"]]}]}"""
        val encoded = Base64.getEncoder().encodeToString(tags.toByteArray())
        val lyrics = parseLyrics("""
            [language:{"content":[{"type":0,"lyricContent":[["b"],["a"]]},{"type":1,"lyricContent":[["旧"],["先"]]}]}]
            [00:03][00:06]B
            [00:01]A
            [00:08]C
            [language:$encoded]
            [language:!!]
        """.trimIndent())
        assertEquals(listOf("先", "后", "后", "末"), lyrics.lines.map { it.translation })
        assertEquals(listOf("a", "b", "b", ""), lyrics.lines.map { it.reading })
    }

    @Test fun independentReadingAndTranslationSurviveAReplacementWithRealWordTiming() {
        val line = parseLyrics("""
            [language:{"content":[{"type":0,"lyricContent":[["a","b"]]},{"type":1,"lyricContent":[[],["两个"]]}]}]
            [00:01]AB
            [00:01]A<00:01.3>B<00:02>
        """.trimIndent()).lines.single()
        assertEquals("两个", line.translation)
        assertEquals("a b", line.reading)
        assertEquals(2, line.words.size)
    }

    @Test fun mixedWidthClustersKeepTheSourceTokenRestsAndBridge() = runBlocking {
        val units = listOf("i", "宽", "e\u0301", "👩🏾‍💻", "🇨🇳")
        val text = units.joinToString("")
        val original = parseLyrics("[1000,8000]<100,1001,0>$text<2050,600,0>长短\n[29000,800]尾")
        val source = original.lines.first()
        val display = LyricDisplay(original).render("original", showProfanity = true)
        val line = display.lines.first()
        assertTrue(line.hasKrcTiming)
        assertEquals(2, source.words.size)
        assertEquals(listOf(text, "长短"), line.words.map { line.text.substring(it.from, it.until) })
        assertEquals(listOf(1100L, 3050L), line.words.map { it.startMs })
        assertEquals(2101L, line.words.first().endMs)
        assertEquals(3650L, line.words.last().endMs)
        assertEquals(source.sungUntilMs, line.sungUntilMs)
        assertEquals(original.rows.interval(4000, 0, 0), display.rows.interval(4000, 0, 0))
        assertEquals(3650L, display.rows.interval(4000, 0, 0)?.startMs)
        val settings = LyricSettings(offset = 50)
        assertNull(display.floatingStep(1049, settings).started)
        assertEquals(line.words.first(), display.floatingStep(1050, settings).word)
        assertEquals(line.words.first(), display.floatingStep(2050, settings).word)
        assertNull(display.floatingStep(2051, settings).word)
        assertEquals(line.words.first(), display.floatingStep(2999, settings).started)
        assertEquals(line.words.last(), display.floatingStep(3000, settings).word)
        assertEquals(FloatingFrame(-1), display.floatingFrame(3600, settings))
        assertEquals(source.words, line.words)
    }

    @Test fun repeatedEnhancedTagsKeepTheirBoundariesWithoutActivatingWordHighlighting() = runBlocking {
        val original = parseLyrics("[00:01][00:05]<00:01.1>W i<00:02>")
        val display = LyricDisplay(original).render("original", showProfanity = true)
        assertEquals(LyricWord(0, 3, 1100, 2000), display.lines[0].words.single())
        assertEquals(LyricWord(0, 3, 5100, 6000), display.lines[1].words.single())
        assertEquals(original.lines, display.lines)
        val settings = LyricSettings(highlightWords = true)
        assertEquals(FloatingStep(FloatingFrame(0), null), display.floatingStep(1550, settings))
        assertEquals(FloatingStep(FloatingFrame(1), null), display.floatingStep(5550, settings))
    }

    @Test fun shortOverlappingOrInstantTokensNeverReorderOrExpandPastTheirBounds() = runBlocking {
        val origin = parseLyrics("[0,4000]<0,1>甲乙<10,500>丙丁<20,0>戊己<500,1000>庚辛")
        val line = LyricDisplay(origin).render("original", showProfanity = true).lines.single()
        assertEquals(origin.lines.single().words, line.words)
        assertEquals(listOf(0L, 10L, 20L, 500L), line.words.map { it.startMs })
        assertEquals(4, line.wordAt(499)?.from)
    }

    @Test fun manyRepeatedAuthoredPhrasesNeverExpandAndDisplayWorkIsCancellable() = runBlocking {
        val stamps = "[00:01]".repeat(130)
        val phrase = "字".repeat(120)
        val lines = List(450) { i ->
            val at = i * 3000L
            LyricLine(at, phrase, words = listOf(LyricWord(0, phrase.length, at, at + 2500)), krc = true)
        }
        val source = LyricTimeline(lines)
        val result = LyricDisplay(source).render("original")
        assertEquals(lines, result.lines)
        assertEquals(lines.size, result.lines.sumOf { it.words.size })
        assertEquals(1, parseLyrics(stamps + phrase + "<00:03>").lines.size)
        val cancellation = assertThrows(CancellationException::class.java) {
            source.processDisplay(null, showProfanity = false) { throw CancellationException("retired document") }
        }
        assertEquals("retired document", cancellation.message)
    }
}
