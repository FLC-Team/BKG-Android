package cn.flc.bk.lyrics

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricTimelineTest {
    @Test fun repeatedLrcTimesRetainSourceTranslationsBeforeSorting() {
        val language = """{"content":[
            {"type":0,"lyricContent":[["a","b"],["c"]]},
            {"type":1,"lyricContent":[["译一"],["译二"]]}
        ]}"""
        val encoded = Base64.getEncoder().encodeToString(language.toByteArray())
        val lyrics = parseLyrics("\uFEFF[language:$encoded]\r\n[00:03.2]甲\r\n[00:01.02][00:02.123]乙")
        assertEquals(listOf(1020L, 2123L, 3200L), lyrics.lines.map { it.startMs })
        assertEquals(listOf("译二", "译二", "译一"), lyrics.lines.map { it.translation })
        assertEquals(listOf("c", "c", "a b"), lyrics.lines.map { it.reading })
    }

    @Test fun krcRetainsSpacesAndUnicodeAndFillsEachTokenFromItsOwnTime() {
        val line = parseLyrics("[1200,1800]<0,100,0>甲 <200,400>乙🌙<800,0,0>!").lines.single()
        assertEquals("甲 乙🌙!", line.text)
        assertEquals(3000L, line.endMs)
        val token = line.words[1]
        assertEquals("乙🌙", line.text.substring(token.from, token.until))
        assertEquals(0f, token.progress(1399), 0f)
        assertEquals(.5f, token.progress(1600), 0f)
        assertEquals(1f, token.progress(1800), 0f)
        assertEquals(1f, line.words.last().progress(2000), 0f)
    }

    @Test fun calibrationCombinesWithFileOffsetBeforeClippingAtTrackStart() {
        val lyrics = parseLyrics("[offset:-1]\n[100,900]<0,900,0>甲\n[00:02]乙\n[offset:300]")
        assertEquals(-200L, lyrics.lines.first().startMs)
        val source = lyrics.lines.first()
        assertSame(source, source.clippedForPlayback(-500))
        val clipped = source.clippedForPlayback(100).words.single()
        assertEquals(LyricWord(0, 1, 100, 700), clipped)
        assertEquals(.5f, clipped.progress(400), 0f)
        assertEquals(-200L, source.words.single().startMs)
        assertEquals(0L, lyrics.lines.first().seekMs(500))
        assertEquals(300L, lyrics.lines.first().seekMs(-999))
        assertEquals(-1, lyrics.activeIndex(299, -500))
        assertEquals(0, lyrics.activeIndex(300, -500))
        assertEquals(1, lyrics.activeIndex(1200, 999))
        assertEquals(0, lyrics.activeIndex(1199, 500))
        assertEquals(1, lyrics.activeIndex(1700, 0))
        assertEquals(0, lyrics.activeIndex(0, 0))
    }

    @Test fun markersWithoutVisibleTimedTextDoNotCreateWordTiming() {
        val rows = parseLyrics("[1000,900]甲<500,200>\n[2000,900]乙<500,200>  \n[3000,900]<500,0>丙")
        assertTrue(rows.lines.take(2).all { !it.hasKrcTiming && it.words.isEmpty() })
        assertEquals(LyricWord(0, 1, 3500, 3500), rows.lines.last().words.single())
    }

    @Test fun onlyKnownIntroAndInterludeIntervalsShowProgress() {
        val lyrics = parseLyrics("[24000,1000]甲\n[00:49.00]乙\n[00:54.00]丙")
        assertEquals(.5f, lyrics.breakProgress(12000, -1, 0)!!, 0f)
        assertNull(lyrics.breakProgress(24500, 0, 0))
        assertEquals(.5f, lyrics.breakProgress(36500, 0, 500)!!, 0f)
        assertNull(lyrics.breakProgress(50000, 1, 0))
        assertNull(lyrics.breakProgress(55000, 2, 0))
    }

    @Test fun simultaneousBilingualRowsAndCorruptLanguageDoNotLoseOriginal() {
        val lyrics = parseLyrics("[language:!!bad]\n[00:01]甲\n[00:01]A\n[00:01]\n[00:60.02]无效")
        assertEquals("甲", lyrics.lines.single().text)
        assertEquals("A", lyrics.lines.single().translation)
        assertTrue(parseLyrics("[language:{]\n[ar:测试]\n[00:01.00]\n[99999999999,2]错误").lines.isEmpty())
    }

    @Test fun blankTimeMarksKeepIndicesWithoutCreatingShortBridges() {
        val lyrics = parseLyrics("[00:00]甲\n[00:01]\n[00:05]乙")
        assertEquals(1, lyrics.activeIndex(3000, 0))
        assertNull(lyrics.breakProgress(3000, 1, 0))
    }
}
