package cn.flc.bk.lyrics

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Check only built-in ICU data. This does not need account, file, network or playback access. */
@RunWith(AndroidJUnit4::class)
class LyricScriptTest {
    @Test fun dictionarySpacingAndMaskingAreIndependentOfTransliteratorAvailability() = runBlocking {
        val phrase = "北京大学图书馆开放时间"
        val source = parseLyrics("""
            [offset:120]
            [language:{"content":[{"type":1,"lyricContent":[["$phrase，  ABC! 滾蛋"]]},{"type":0,"lyricContent":[["damn","$phrase"]]}]}]
            [1500,1200]<0,200>北京大<200,500>学图书馆开放时间<700,150>，  Da<850,200>mN!<1050,150>🌙
        """.trimIndent())
        val display = LyricDisplay(source)
        val original = source.lines.single()
        val first = async { display.render("original", segmentLyrics = true) }
        val second = async { display.render("original", segmentLyrics = true) }
        val result = first.await()
        assertSame(result, second.await())
        val line = result.lines.single()
        // Android releases carry different word dictionaries. Assert added spacing and
        // exact preservation of the surrounding punctuation, not one dictionary's split.
        val words = line.text.substringBefore('，')
        assertTrue(' ' in words)
        assertEquals(phrase, words.replace(" ", ""))
        assertEquals("$words，  ****!🌙", line.text)
        assertEquals("$words，  ABC! **", line.translation)
        assertEquals("damn $phrase", line.reading)
        assertEquals(original.seekMs(100), line.seekMs(100))
        assertEquals(original.endMs, line.endMs)
        assertEquals(original.words.size, line.words.size)
        for ((before, after) in original.words.zip(line.words)) {
            assertEquals(before.startMs, after.startMs)
            assertEquals(before.endMs, after.endMs)
        }
        assertEquals("北京大", line.words[0].let { line.text.substring(it.from, it.until).replace(" ", "") })
        assertEquals("学图书馆开放时间", line.words[1].let { line.text.substring(it.from, it.until).replace(" ", "") })
        assertEquals("，  **", line.words[2].let { line.text.substring(it.from, it.until) })
        assertEquals("**!", line.words[3].let { line.text.substring(it.from, it.until) })
        assertEquals("🌙", line.words[4].let { line.text.substring(it.from, it.until) })
        assertEquals("$phrase，  ****!🌙", display.render("original").lines.single().text)
        assertEquals("$words，  DamN!🌙",
            display.render("original", segmentLyrics = true, showProfanity = true).lines.single().text)
        assertSame(source, display.render("original", showProfanity = true))
        assertEquals("$phrase，  DamN!🌙", original.text)
    }

    @Test fun foreignScriptGuardsAllPrimaryRowsButNotChineseCaptionsOrMasking() = runBlocking {
        val phrase = "北京大学图书馆开放时间"
        for (sample in listOf("かな", "ｶﾅ", "한글")) {
            val raw = LyricTimeline(listOf(
                LyricLine(0, "$sample damn", translation = "$sample $phrase damn"),
                LyricLine(1000, "$phrase 滚蛋", translation = "$phrase damn", reading = "damn")
            ))
            val display = LyricDisplay(raw)
            val result = display.render("original", segmentLyrics = true)
            assertEquals("$sample ****", result.lines.first().text)
            assertEquals("$sample $phrase ****", result.lines.first().translation)
            assertEquals("$phrase **", result.lines.last().text)
            val caption = result.lines.last().translation.removeSuffix(" ****")
            assertTrue(' ' in caption)
            assertEquals(phrase, caption.replace(" ", ""))
            assertEquals("damn", result.lines.last().reading)
        }
    }

    @Test fun longDictionaryRunsNeitherDuplicateNorDropUtf16AtWorkerCheckpoints() = runBlocking {
        val before = "北京大学图书馆".repeat(585) // 4095 UTF-16 units
        val middle = "𠀀" + "x".repeat(9000) + "🌙"
        val after = "中文词典".repeat(1500)
        val body = before + middle + after
        val raw = LyricTimeline(listOf(LyricLine(0, body, words = listOf(
            LyricWord(0, before.length, 0, 300),
            LyricWord(before.length, before.length + middle.length, 300, 600),
            LyricWord(before.length + middle.length, body.length, 600, 800)
        ))))
        val display = LyricDisplay(raw)
        val rendered = display.render("original", segmentLyrics = true)
        val line = rendered.lines.single()
        assertSame(rendered, display.render("original", segmentLyrics = true))
        assertEquals(body, line.text.replace(" ", ""))
        assertFalse("  " in line.text)
        assertEquals(listOf(before, middle, after),
            line.words.map { line.text.substring(it.from, it.until).replace(" ", "") })
        assertTrue(line.words.first().until > before.length)
        assertTrue(line.words.last().until - line.words.last().from > after.length)
        assertEquals(body, raw.lines.single().text)
    }

    @Test fun foreignOriginalsSurviveBothConversionDirectionsAndTranslationsStillConvert() = runBlocking {
        val supported = supportedLyricScripts()
        for (sample in listOf("かな", "한글", "カナ ABC 한글")) {
            val raw = LyricTimeline(listOf(
                LyricLine(0, sample, translation = "汉语 漢語", reading = "ABC 漢語"),
                LyricLine(1000, "汉语 漢語", translation = "$sample 汉语 漢語",
                    words = listOf(LyricWord(0, 2, 1000, 1500), LyricWord(3, 5, 1500, 2000)))
            ))
            val display = LyricDisplay(raw)
            for (script in listOf("simplified", "traditional")) {
                val result = display.render(script)
                val expected = when {
                    script !in supported -> "汉语 漢語"
                    script == "simplified" -> "汉语 汉语"
                    else -> "漢語 漢語"
                }
                assertEquals(expected, result.lines.first().translation)
                assertEquals("ABC 漢語", result.lines.first().reading)
                assertEquals(raw.lines.last(), result.lines.last())
            }
            assertEquals("汉语 漢語", raw.lines.first().translation)
        }
    }

    @Test fun installedConvertersPreserveTheOriginalAndKrcTiming() = runBlocking {
        val supported = supportedLyricScripts()
        if (Build.VERSION.SDK_INT < 29) assertTrue(supported.isEmpty())
        val raw = parseLyrics("[offset:200]\n[1200,1000]<0,500>汉语 🌙<500,500>漢語")
        val display = LyricDisplay(raw)
        val samples = mapOf("simplified" to "汉语 🌙汉语", "traditional" to "漢語 🌙漢語")
        for ((script, expected) in samples) {
            val result = display.render(script)
            val line = result.lines.single()
            assertEquals(if (script in supported) expected else raw.lines.single().text, line.text)
            assertEquals(raw.lines.single().words, line.words)
            assertEquals(1_200L, line.seekMs(-200))
            assertSame(result, display.render(script))
        }
        assertSame(raw, display.render("original"))
        assertSame(raw, display.render("unrecognized"))
        assertEquals("汉语 🌙漢語", raw.lines.single().text)
    }
}
