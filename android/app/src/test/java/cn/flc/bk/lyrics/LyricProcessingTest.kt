package cn.flc.bk.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LyricProcessingTest {
    // Deliberately offer punctuation, whitespace and the middle of a surrogate pair.
    // Only valid adjacent-Han boundaries should ever be decorated.
    private val everyIndex = LyricWordBreaks { text, boundary ->
        for (i in 0..text.length) boundary(i)
    }

    private fun mask(text: String) = LyricTimeline(listOf(LyricLine(0, text)))
        .processDisplay(null, showProfanity = false).lines.single().text

    @Test fun vocabularyAndWholeWordRulesUseTheOriginalUnicodeNeighbors() {
        val examples = listOf(
            "motherfuck", "MotherFucker", "motherfuckers", "motherfucking",
            "fuck", "FUCKERS", "fucker", "fucking", "fucked", "fucks", "bullshit",
            "shit", "shitty", "shitting", "shitted", "shits", "asshole", "assholes",
            "bitch", "bitches", "bitching", "bastard", "bastards", "damn", "Damned",
            "操你妈", "艹你媽", "草你妈", "他媽的", "她妈的", "你媽的", "傻逼", "煞屄",
            "妈的", "媽的", "王八蛋", "狗娘養的", "狗娘养的", "滾蛋", "滚蛋"
        )
        assertEquals(examples.joinToString(" / ") { "*".repeat(it.length) }, mask(examples.joinToString(" / ")))
        val keep = "石damn damn甲 _damn damn_ 3damn Ⅸdamn damn² 𠀀damn damn𠀀 𝟘damn αdamn damnés motherfucked"
        assertEquals(keep, mask(keep))
        assertEquals("🌙****! **damn ****·**", mask("🌙damn! 滚蛋damn damn·滾蛋"))
        val prefix = ".".repeat(2046)
        assertEquals(prefix + "************* **", mask(prefix + "motherfuckers 滚蛋"))
        assertEquals(prefix + "motherfuckers甲", mask(prefix + "motherfuckers甲"))
    }

    @Test fun fullKrcPhraseIsMaskedBeforeSpacingAndKeepsItsTimestampTokens() {
        val raw = parseLyrics("""
            [offset:170]
            [language:{"content":[{"type":0,"lyricContent":[["damn","甲乙"]]},{"type":1,"lyricContent":[["甲乙 滾蛋!"]]}]}]
            [1200,1800]<0,200>Fu<200,200>Ck! 王<400,200>八<600,200>蛋，甲<800,300>乙🌙
        """.trimIndent())
        val display = raw.processDisplay(everyIndex, showProfanity = false)
        val line = display.lines.single()
        val original = raw.lines.single()
        assertEquals("****! ***，甲 乙🌙", line.text)
        assertEquals(listOf("**", "**! *", "*", "*，甲", " 乙🌙"),
            line.words.map { line.text.substring(it.from, it.until) })
        assertEquals("甲 乙 **!", line.translation)
        assertSame(original.reading, line.reading)
        assertEquals("damn 甲乙", line.reading)
        assertEquals("FuCk! 王八蛋，甲乙🌙", original.text)
        assertEquals("甲乙 滾蛋!", original.translation)
        assertSame(original.words, raw.processDisplay(null, false).lines.single().words)
        assertEquals(original.words.map { it.startMs to it.endMs }, line.words.map { it.startMs to it.endMs })
        assertEquals(530L, line.seekMs(500))
        assertEquals(original.endMs, line.endMs)
        assertEquals(.5f, line.wordAt(1980)!!.progress(1980), 0f)
        assertSame(raw, raw.processDisplay(null, showProfanity = true))
    }

    @Test fun protectTheWholeOriginalButClassifyTranslationsSeparatelyAndStillMask() {
        for (mark in listOf("かな", "한글", "ｶﾅ", "한")) {
            val shared = "汉字 damn"
            val raw = LyricTimeline(listOf(
                LyricLine(0, shared, translation = shared, reading = shared),
                LyricLine(1000, "$mark 汉字 滚蛋", translation = "漢字 $mark damn")
            ))
            val result = raw.processDisplay(everyIndex, showProfanity = false)
            assertEquals("汉字 ****", result.lines.first().text)
            assertEquals("汉 字 ****", result.lines.first().translation)
            assertSame(shared, result.lines.first().reading)
            assertEquals("$mark 汉字 **", result.lines.last().text)
            assertEquals("漢字 $mark ****", result.lines.last().translation)
            val unmasked = raw.processDisplay(everyIndex, showProfanity = true).lines.first()
            assertSame(shared, unmasked.text)
            assertEquals("汉 字 damn", unmasked.translation)
        }
    }

    @Test fun supplementalHanAndAccentPreserveUtf16AndSameTimeRowsStayDistinct() {
        val raw = parseLyrics("""
            [2000,1000]<0,200>甲<200,300>乙🌙<500,500>丙
            [2000,1000]<0,500>é  丙<500,500>丁，  戊 己
        """.trimIndent())
        val converted = raw.displayCopy { it.replace("甲", "𠀀") }
        val result = converted.processDisplay(everyIndex, showProfanity = false)
        assertEquals(2, result.lines.size)
        assertEquals(1, result.activeIndex(2000, 0))
        val (first, second) = result.lines
        assertEquals("𠀀 乙🌙丙", first.text)
        assertEquals(listOf("𠀀", " 乙🌙", "丙"), first.words.map { first.text.substring(it.from, it.until) })
        assertEquals(2, first.words[1].from)
        assertEquals(6, first.words[1].until)
        assertEquals("é  丙 丁，  戊 己", second.text)
        assertEquals(" 丁，  戊 己", second.words.last().let { second.text.substring(it.from, it.until) })
        assertEquals("甲乙🌙丙", raw.lines.first().text)
        val broken = LyricLine(0, "🌙甲乙 damn", words = listOf(LyricWord(0, 1, 0, 20)))
        val kept = LyricTimeline(listOf(broken)).processDisplay(everyIndex, false).lines.single()
        assertEquals("🌙甲乙 ****", kept.text)
        assertSame(broken.words, kept.words)
    }

    @Test fun repeatedEnhancedStampsReuseTextAfterLengthChangingConversionButKeepTheirOwnTimes() {
        val raw = parseLyrics(buildString {
            repeat(32) { append("[00:00.").append(it.toString().padStart(3, '0')).append(']') }
            append("<00:00.000>甲<00:00.200>乙").append("🌙".repeat(8192)).append("<00:01.000>")
        })
        var conversions = 0
        var visits = 0
        val converted = raw.displayCopy { conversions++; it.replace("甲", "甲甲") }
        val result = converted.processDisplay(LyricWordBreaks { text, boundary ->
            visits++
            assertTrue(text.startsWith("甲甲乙"))
            boundary(2)
        }, false)
        assertEquals(3, conversions)
        assertEquals(1, visits)
        assertSame(result.lines.first().text, result.lines.last().text)
        for ((index, line) in result.lines.withIndex()) {
            assertEquals(index + 200L, line.words.last().startMs)
            assertEquals(index + 1000L, line.words.last().endMs)
            assertEquals(2, line.words.last().from)
            assertTrue(line.text.startsWith("甲甲 乙"))
        }
    }

    @Test fun cancellationInterruptsBothAMatchlessScanAndAnActiveBoundaryWalk() {
        var checks = 0
        val ascii = LyricTimeline(listOf(LyricLine(0, "x".repeat(65536))))
        assertThrows(CancellationException::class.java) {
            ascii.processDisplay(null, false) {
                if (++checks == 4) throw CancellationException("retired")
            }
        }
        var visits = 0
        val han = LyricTimeline(listOf(LyricLine(0, "甲".repeat(8192))))
        assertThrows(CancellationException::class.java) {
            han.processDisplay(LyricWordBreaks { text, boundary ->
                for (i in text.indices) {
                    visits++
                    boundary(i)
                }
            }, true) { if (visits > 300) throw CancellationException("retired") }
        }
        assertTrue(visits in 301..1024)
        assertEquals(8192, han.lines.first().text.length)
    }

    @Test fun sharedDisplayDropsNoOriginalAndCachesOnlyTheRequestedPreferences() = runBlocking {
        val raw = parseLyrics("[00:01]damn!")
        val display = LyricDisplay(raw)
        val masked = display.render("original")
        assertEquals("****!", masked.lines.single().text)
        assertSame(masked, display.render("original"))
        assertSame(raw, display.render("original", showProfanity = true))
        assertSame(masked, display.render("original", showProfanity = false))
        assertEquals("damn!", raw.lines.single().text)
    }
}
