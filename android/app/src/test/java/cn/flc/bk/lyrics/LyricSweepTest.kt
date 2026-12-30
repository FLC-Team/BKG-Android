package cn.flc.bk.lyrics

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LyricSweepTest {
    private suspend fun LyricTimeline.floatingDisplay() =
        LyricDisplay(this).render("original", showProfanity = true)

    @Test fun aLaterWordCanFinishWhileAnEarlierWordIsStillFilling() {
        val line = LyricLine(1000, "ABCDEF", krc = true, words = listOf(
            LyricWord(0, 4, 1000, 2000), LyricWord(4, 5, 1100, 1300),
            LyricWord(5, 6, 2500, 2600)
        ))
        assertTrue(line.hasOverlappingWords)
        val timing = OverlappingWords(line.words)
        fun ink(ms: Long): List<String> = buildList {
            timing.paint(ms, completed = { from, until -> add(line.text.substring(from, until)) },
                partial = { word, fraction -> add(line.text.substring(word.from, word.until) + fraction) })
        }
        assertEquals(listOf("ABCD0.625", "E"), ink(1625))
        assertTrue(timing.activeAt(1625))
        assertEquals(listOf("ABCDE"), ink(2000))
        assertFalse(timing.activeAt(2250))
        assertEquals(listOf("ABCDEF"), ink(2600))
        assertEquals(listOf("ABCD0.2", "E0.5"), ink(1200))
        assertTrue(ink(999).isEmpty())
        assertFalse(timing.activeAt(999))
        assertEquals(2000L, LyricTimeline(listOf(line.copy(words = line.words.take(2)))).panEnd(0))
    }

    @Test fun regularLrcKeepsOnlyRowTimingIncludingTheLastLine() = runBlocking {
        val source = parseLyrics("[offset:100]\n[00:01]甲乙丙\n[00:02.001]丁")
        val display = source.floatingDisplay()
        val line = display.lines.first()
        assertEquals(listOf(900L, 1901L), display.lines.map { it.startMs })
        assertEquals(source.lines, display.lines)
        assertTrue(source.lines.all { it.words.isEmpty() })
        assertNull(line.endMs)
        assertNull(line.sungUntilMs)
        assertEquals(source.activeIndex(1_500, 450), display.activeIndex(1_500, 450))
        val settings = LyricSettings(offset = 450, highlightWords = true)
        assertEquals(FloatingStep(FloatingFrame(0), null), display.floatingStep(1_450, settings))
        assertEquals(FloatingStep(FloatingFrame(1), null), display.floatingStep(1_451, settings))
    }

    @Test fun blankAndRepeatedTimestampsDoNotGenerateWordsEvenWhenACaptionIsPresent() = runBlocking {
        val source = parseLyrics("[00:01]甲乙\n[00:01]AB\n[00:03]\n[00:08]丙丁")
        val display = source.floatingDisplay()
        assertEquals("AB", display.lines.first().translation)
        assertTrue(display.lines.all { it.words.isEmpty() })
        assertEquals(3_000L, display.lines[1].startMs)
        assertEquals(FloatingFrame(-1), display.floatingFrame(3_000, LyricSettings()))
        assertEquals(source.breakProgress(5_000, 1, 0), display.breakProgress(5_000, 1, 0))
        assertNull(display.breakProgress(40_000, 2, 0))
        val sameTime = LyricTimeline(listOf(
            LyricLine(500, "甲"), LyricLine(500, "乙", reading = "b"), LyricLine(1800, "丙")
        )).floatingDisplay()
        assertEquals(listOf(500L, 500L, 1_800L), sameTime.lines.map { it.startMs })
        assertTrue(sameTime.lines.all { it.words.isEmpty() })
        assertEquals("b", sameTime.lines[1].reading)
    }

    @Test fun knownWordsAndExplicitEndsWinAndBrokenKrcDoesNotInventAnInterval() = runBlocking {
        val source = parseLyrics("[1000,2000]<0,50,0>甲<50,0,0>乙\n" +
            "[00:04]<00:04.200>丙<00:05>丁\n[7000,1500]文字\n[9000,0]未定\n[00:13]末")
        val display = source.floatingDisplay()
        assertEquals(source.lines, display.lines)
        assertEquals(listOf(true, false, false, false, false), display.lines.map { it.hasKrcTiming })
        assertTrue(display.lines.drop(2).all { it.words.isEmpty() })
        assertEquals(8_500L, display.lines[2].sungUntilMs)
        assertNull(display.lines[3].sungUntilMs)
        assertNull(display.lines.last().sungUntilMs)
        val settings = LyricSettings(highlightWords = true)
        assertEquals(display.lines[0].words.last(), display.floatingStep(1_050, settings).word)
        assertEquals(FloatingStep(FloatingFrame(1), null), display.floatingStep(5_100, settings))
        assertEquals(FloatingStep(FloatingFrame(2), null), display.floatingStep(7_750, settings))
        val precise = LyricTimeline(listOf(LyricLine(100, "记录", endMs = 25_100, krc = true)))
        val row = precise.floatingDisplay().lines.single()
        assertEquals(25_100L, row.sungUntilMs)
        assertTrue(row.words.isEmpty())
    }

    @Test fun longGapsAndUnknownOrInvalidTrackLengthsAffectOnlyViewportTravel() = runBlocking {
        val display = parseLyrics("[00:01]甲\n[00:21]乙\n[00:41.001]丙").floatingDisplay()
        for (duration in listOf(0L, -1L, 41_000L, 61_002L, Long.MAX_VALUE)) {
            assertEquals(listOf(21_000L, 24_000L, 44_001L), display.lines.indices.map { display.panEnd(it, duration) })
        }
        assertEquals(61_001L, display.panEnd(2, 61_001L))
        assertTrue(display.lines.all { it.words.isEmpty() && it.endMs == null && it.sungUntilMs == null })
        assertNull(display.breakProgress(52_000, 2, 0))
    }

    @Test fun creditRecognitionIsIndependentOfWholeLineLrcHighlighting() = runBlocking {
        val credits = listOf("作词: 甲", " 作曲：乙", "編 曲 ： 丙", "演唱:丁", "歌手：A",
            "詞／曲: 乙", "製作人：丙", "混音：丁", "Lyrics By: A", "Composed by：B")
        credits.forEach { assertTrue(it, isLyricCredit(it)) }
        val static = LyricTimeline((credits + "   ").mapIndexed { i, text -> LyricLine(i * 1000L, text) })
        assertEquals(static.lines, static.floatingDisplay().lines)
        for (ordinary in listOf("", "歌手", "作词者来信", "这次演唱：甲", "第一段：标题", "A:B")) {
            assertFalse(ordinary, isLyricCredit(ordinary))
        }
        assertTrue(parseLyrics("[00:01]这次演唱：甲").floatingDisplay().lines.single().words.isEmpty())
    }

    @Test fun bothDisplaysRetainTheOriginalTokenAndOnlyKrcDrivesWordHighlighting() = runBlocking {
        for (raw in listOf("[00:01]A B", "[00:01]A <00:02>B<00:04>", "[1000,3000]<0,3000,0>A B")) {
            val original = parseLyrics(raw)
            val full = LyricDisplay(original, fullScreen = true).render("original", showProfanity = true).lines.single()
            val floating = original.floatingDisplay()
            assertEquals(original.lines.single().words, full.words)
            assertEquals(full, floating.lines.single())
            val step = floating.floatingStep(2_500, LyricSettings(highlightWords = true))
            if (full.krc) {
                assertTrue(full.hasKrcTiming)
                assertEquals(LyricWord(0, 3, 1_000L, 4_000L), full.words.single())
                assertEquals(full.words.single(), step.word)
                assertEquals(.5f, checkNotNull(step.word).progress(2_500), 0f)
            } else {
                assertFalse(full.hasKrcTiming)
                assertEquals(FloatingStep(FloatingFrame(0), null), step)
            }
        }
    }

    @Test fun bothDisplaysClipTheSameKrcTokenAtAudioZeroAfterBothOffsets() = runBlocking {
        val source = parseLyrics("[offset:300]\n[100,900]<0,900>甲乙")
        val settings = LyricSettings(offset = 100, highlightWords = true)
        val full = LyricDisplay(source, fullScreen = true).render("original", showProfanity = true)
        val token = full.lines.single().clippedForPlayback(settings.offset).words.single()
        val floating = source.floatingDisplay()
        assertEquals(LyricWord(0, 2, 100, 700), token)
        assertEquals(token, floating.floatingStep(0, settings).word)
        assertEquals(token, floating.floatingStep(300, settings).word)
        assertNull(floating.floatingStep(600, settings).word)
        assertEquals(-200L, source.lines.single().words.single().startMs)
    }

    @Test fun sourceTokensKeepDifferentDurationsRestsAndOverlapsOnBothDisplays() = runBlocking {
        val raw = "[offset:100]\n[1100,5000]<50,80,0>AB<900,2400>宽i<1000,200,0>CD<3750,0>末"
        val original = parseLyrics(raw)
        val full = LyricDisplay(original, fullScreen = true).render("original").lines.single()
        assertEquals(full, LyricDisplay(original).render("original").lines.single())
        assertEquals(listOf(LyricWord(0, 2, 1050, 1130), LyricWord(2, 4, 1900, 4300),
            LyricWord(4, 6, 2000, 2200), LyricWord(6, 7, 4750, 4750)), full.words)
        val overlap = OverlappingWords(full.words)
        val ink = mutableListOf<String>()
        fun at(ms: Long): List<String> {
            ink.clear()
            overlap.paint(ms, { start, end -> ink.add(full.text.substring(start, end)) },
                { word, fraction -> ink.add(full.text.substring(word.from, word.until) + fraction) })
            return ink.toList()
        }
        assertEquals(emptyList<String>(), at(1049))
        assertEquals(listOf("AB0.5"), at(1090))
        assertEquals(listOf("AB"), at(1899))
        assertEquals(listOf("AB", "宽i0.5", "CD"), at(3100))
        assertEquals(listOf(full.text), at(4750))
        assertEquals(listOf("AB"), at(1130))
    }

    @Test fun visibleUnitsPreserveSurrogatePairsAccentsEmojiFamiliesFlagsAndSpaces() = runBlocking {
        val units = listOf("甲", "e\u0301", "👩🏾‍💻", "👨‍👨‍👧‍👧", "🇨🇳", "🇺🇸", "1️⃣", "乙")
        val text = units.joinToString("")
        val tags = units.mapIndexed { i, unit -> "<" + i * 1000 + ",1000>$unit" }.joinToString("")
        val line = parseLyrics("[0,8000]$tags").floatingDisplay().lines.single()
        assertEquals(text, line.text)
        assertEquals(units, line.words.map { text.substring(it.from, it.until) })
        line.words.forEachIndexed { i, word ->
            assertEquals(i * 1000L, word.startMs)
            assertEquals(.5f, word.progress(word.startMs + 500L), 0f)
            assertSame(word, line.wordAt(word.startMs))
        }
        val spaced = parseLyrics("[0,4000]<0,2000> 甲 <2000,2000>乙 ").floatingDisplay().lines.single()
        assertEquals(listOf(" 甲 ", "乙 "), spaced.words.map { spaced.text.substring(it.from, it.until) })
        assertEquals(2_000L, spaced.words[1].startMs)
    }

    @Test fun crowdedLinesAndRepeatedTagsNeverAcquireSyntheticRanges() = runBlocking {
        val long = "字".repeat(10_000)
        val text = "甲".repeat(100)
        val rows = List(800) { LyricLine(it * 2000L, text) }
        val source = LyricTimeline(rows + LyricLine(1_600_000, long))
        val display = source.floatingDisplay()
        assertEquals(rows.size + 1, display.lines.size)
        assertTrue(display.lines.all { it.words.isEmpty() })
        assertEquals(long, display.lines.last().text)
        val short = parseLyrics("[0,2]<0,2>甲乙丙").floatingDisplay()
        assertEquals(LyricWord(0, 3, 0L, 2L), short.lines.single().words.single())
    }

    @Test fun aSingleKrcRangeFollowsMeasuredRowsIncludingRightToLeft() = runBlocking {
        val text = "字".repeat(200)
        val word = parseLyrics("[0,4000]<0,4000>$text").floatingDisplay().lines.single().words.single()
        val parts = listOf(LyricFragment(0, 100, 0f, 50f, false), LyricFragment(100, 200, 10f, 160f, true))
        val fill = checkNotNull(parts.fillAt(word.progress(2_500L)))
        assertEquals(100, fill.completed)
        assertEquals(85f, fill.edge, .001f)
    }
}
