package cn.flc.bk.lyrics

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

/** Synthetic object labels only. No source requests or stored settings. */
class LyricTranslationTest {
    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    @Test fun fullScreenPreservesPlainChorusVoicesAndOnlyInfersBilingualStacksAcrossScripts() {
        val paired = parseLyrics("[00:01]AB\n[00:01]CD\n[00:03]EF")
        val full = paired.fullScreenVoices()
        assertEquals(listOf("AB", "CD", "EF"), full.lines.map { it.text })
        assertFalse(full.rows.hasTranslation)
        assertEquals(1, full.activeIndex(1_000, 0))
        assertEquals(2, paired.lines.size)
        val bilingual = parseLyrics("[00:01]Box\n[00:01]纸盒")
        assertSame(bilingual, bilingual.fullScreenVoices())
        assertEquals("纸盒", bilingual.lines.single().translation)
        for (row in listOf("東京の箱" to "东京的盒子", "A: 漢字와" to "A: 汉字和", "A: Book" to "A: 书")) {
            val labeled = parseLyrics("[00:01]${row.first}\n[00:01]${row.second}")
            assertSame(labeled, labeled.fullScreenVoices())
            assertEquals(row.second, labeled.lines.single().translation)
        }
        val voices = parseLyrics("[00:01]あ\n[00:01]ア")
        assertEquals(listOf("あ", "ア"), voices.fullScreenVoices().lines.map { it.text })
        val explicit = LyricTimeline(listOf(LyricLine(1_000, "AB", translation = "CD")))
        assertSame(explicit, explicit.fullScreenVoices())
        val words = parseLyrics("[00:01]A<00:01.5>B\n[00:01]CD")
        assertSame(words, words.fullScreenVoices())
        assertTrue(words.lines.single().hasSourceWords)
    }

    @Test fun supplementalChineseCaptionsFollowTheSourceBeforeRepeatsBlanksAndSorting() {
        val labels = """{"content":[{"type":0,"lyricContent":[[],[],["tsu","kue"]]},""" +
            """{"type":1,"lyricContent":[["窗户","ignored"],[],["桌子"],["纸盒"]]}]}"""
        val encoded = encode("\uFEFF$labels")
        val body = "\uFEFF[00:08][00:10]창문\r\n[00:02]\r\n[00:01]つくえ\r\n[00:06]Box"
        for (payload in listOf(labels, "\uFEFF$labels", encoded, encoded.trimEnd('='),
            encoded.chunked(11).joinToString(" \t\u000C"))) {
            val timeline = parseLyrics("$body\r\n[language:$payload]")
            assertEquals(listOf("つくえ", "", "Box", "창문", "창문"), timeline.lines.map { it.text })
            assertEquals(listOf("桌子", "", "纸盒", "窗户", "窗户"), timeline.lines.map { it.translation })
            assertEquals("tsu kue", timeline.lines.first().reading)
            val settings = LyricSettings(blurEnabled = false)
            assertTrue(CaptionField.TRANSLATION.present(timeline.rows))
            assertEquals(listOf("桌子"), timeline.lines.first().captions(settings))
            assertEquals(listOf("tsu kue"), timeline.lines.first().captions(
                settings.copy(translation = false, reading = true)))
            assertTrue(timeline.lines.last().captions(settings.copy(translation = false)).isEmpty())
        }
    }

    @Test fun authoredReadingsIdentifyTheirOwnRowAndDecodedWordRowsStayIndependent() {
        val reading = """[language:{"content":[{"type":0,"lyricContent":[[],["tsu","kue"]]}]}]"""
        val line = parseLyrics("[00:01]桌子\n[00:01]つくえ\n$reading").lines.single()
        assertEquals("つくえ", line.text)
        assertEquals("桌子", line.translation)
        assertEquals("tsu kue", line.reading)

        val captions = """[language:{"content":[{"type":1,"lyricContent":[["纸盒"],["桌子"]]}]}]"""
        val pair = parseLyrics("[1000,500]<0,200>Box\n[1000,500]<0,450>つくえ\n$reading\n$captions")
        assertEquals(listOf("纸盒", "桌子"), pair.lines.map { it.translation })
        assertEquals(listOf("", "tsu kue"), pair.lines.map { it.reading })
        assertEquals(listOf(1_200L, 1_450L), pair.lines.map { it.words.single().endMs })
    }

    @Test fun corruptedOptionalDataCannotReplaceAValidTranslationOrHideTheSource() {
        val raw = """{"content":[{"type":1,"lyricContent":[["圆形"]]}]}"""
        val body = "[language:$raw]\n[00:01]Circle"
        val malformed = raw.replace("圆形", "?").toByteArray().apply {
            this[indexOf('?'.code.toByte())] = 0xff.toByte()
        }
        val badType = raw.replace(":1,", ":1.5,").replace("圆形", "错行")
        for (payload in listOf(encode(raw).let { it.take(6) + "#" + it.drop(6) },
            Base64.getEncoder().encodeToString(malformed), badType)) {
            val line = parseLyrics("$body\n[language:$payload]").lines.single()
            assertEquals("Circle", line.text)
            assertEquals("圆形", line.translation)
            assertFalse(parseLyrics("[language:$payload]\n[00:01]Circle").rows.hasTranslation)
        }
    }

    @Test fun theOnlyWordTimedRowKeepsItsOffsetsEvenWhenTheTranslationIsFirst() {
        val words = "[00:05][00:01]<00:05.10>Blue <00:05.50>box<00:06.00>"
        val note = "[00:05][00:01]蓝色盒子"
        val plain = "[00:05][00:01]Blue box"
        for (text in listOf("$note\n$words", "$words\n$note", "$note\n$plain\n$words",
            "$plain\n$note\n$words", "$words\n$note\n$plain")) {
            val lines = parseLyrics("[offset:100]\n$text").lines
            assertEquals(2, lines.size)
            assertEquals(listOf(900L, 4_900L), lines.map { it.startMs })
            assertEquals(listOf(1_900L, 5_900L), lines.map { it.endMs })
            assertEquals(listOf(1_000L, 5_000L), lines.map { it.words.first().startMs })
            for (line in lines) {
                assertEquals("Blue box", line.text)
                assertEquals("蓝色盒子", line.translation)
                assertEquals("box", line.words.last().let { line.text.substring(it.from, it.until) })
            }
        }
    }

    @Test fun explicitTranslationAndReadingTakePriorityButUnrelatedRowsRemainSeparate() {
        val labels = """{"content":[{"type":1,"lyricContent":[[],["桌子"]]},""" +
            """{"type":0,"lyricContent":[[],["tsu","kue"]]}]}"""
        val meta = "[language:$labels]"
        val line = parseLyrics("[00:01]桌子\n[00:01]つくえ\n$meta").lines.single()
        assertEquals("つくえ", line.text)
        assertEquals("桌子", line.translation)
        assertEquals("tsu kue", line.reading)
        val distinct = parseLyrics("[00:01]无关\n[00:01]つくえ\n$meta")
        assertEquals(listOf("无关", "つくえ"), distinct.lines.map { it.text })
        assertEquals("桌子", distinct.lines.last().translation)
        val plain = parseLyrics("[00:01]盒子\n[00:01]Box").lines.single()
        assertEquals("盒子", plain.text)
        assertEquals("Box", plain.translation)
        assertFalse(parseLyrics("[00:01]つくえ\n[00:02]창문\n[00:03]Box").rows.hasTranslation)
    }

    @Test fun ordinaryCopiesCannotTakeTheActiveSlotFromTheOnlyTimedPart() {
        val timed = "[1000,3000]<50,300>Bo<500,200>x"
        val labels = """[language:{"content":[{"type":1,"lyricContent":[["纸盒"]]},""" +
            """{"type":0,"lyricContent":[[],["bo","x"]]}]}]"""
        for (plain in listOf("[1000,3000]Box", "[00:01]Box")) {
            for (rows in listOf("$plain\n$timed", "$timed\n$plain")) {
                val parsed = parseLyrics("[offset:100]\n$rows\n$labels\n[00:02]Box")
                assertEquals(2, parsed.lines.size)
                val line = parsed.lines[parsed.activeIndex(1_500, 0)]
                assertTrue(line.krc && line.hasSourceWords)
                assertEquals(900L, line.startMs)
                assertEquals(3_900L, line.endMs)
                assertEquals(listOf(950L, 1_400L), line.words.map { it.startMs })
                assertEquals(1_600L, line.sungUntilMs)
                assertEquals("纸盒", line.translation)
                assertEquals("bo x", line.reading)
                assertFalse(parsed.lines.last().hasSourceWords)
            }
        }
        val open = parseLyrics("[1000,3000]Box\n[00:01]Bo<00:01.5>x").lines.single()
        assertFalse(open.krc)
        assertTrue(open.hasSourceWords)
        assertEquals(1_500L, open.lastWordEndMs)
        assertNull(open.sungUntilMs)
    }

    @Test fun aMirroredSourceRetainsTheSeparateLrcTranslationInAnyOrder() {
        val timed = "[1000,3000]<100,500>Box"
        val plain = "[00:01]Box"
        val note = "[00:01]纸盒"
        for (rows in listOf("$timed\n$plain\n$note", "$note\n$plain\n$timed", "$plain\n$note\n$timed",
            "$note\n$timed\n$plain", "$plain\n$timed\n$note", "$timed\n$note\n$plain")) {
            val line = parseLyrics(rows).lines.single()
            assertTrue(line.krc)
            assertEquals("Box", line.text)
            assertEquals("纸盒", line.translation)
            assertEquals(1_600L, line.words.single().endMs)
        }
        val repeated = parseLyrics("[1000,3000]Box\n$plain\n$timed").lines.single()
        assertEquals(1_600L, repeated.lastWordEndMs)
    }

    @Test fun conflictingCaptionsAndIndependentVoicesAreNeverDiscardedOrReassigned() {
        val first = "[1000,3000]<0,400>Box"
        val second = "[1000,3000]<100,700>Box"
        val plain = "[00:01]Box"
        for (type in 0..1) {
            val labels = """[language:{"content":[{"type":$type,"lyricContent":[["A"],["B"]]}]}]"""
            for (timed in listOf(first, "[00:01]Bo<00:01.5>x")) {
                val lines = parseLyrics("$timed\n$plain\n$labels").lines
                assertEquals(listOf("A", "B"), lines.map { if (type == 0) it.reading else it.translation })
            }
        }
        val metadata = """[language:{"content":[{"type":1,"lyricContent":[[],["纸盒"]]}]}]"""
        val voices = parseLyrics("$first\n$plain\n$second\n$metadata").lines
        assertEquals(listOf(1_400L, null, 1_800L), voices.map { it.lastWordEndMs })
        assertEquals(listOf("", "纸盒", ""), voices.map { it.translation })
        assertEquals(2, parseLyrics("$first\n[1000,2000]Box").lines.size)
        assertEquals(2, parseLyrics("$first\n[00:01]Bo<00:01.5>x").lines.size)
        assertEquals(2, parseLyrics("$first\n[00:01]Circle").lines.size)
        val enhanced = "[00:01]Bo<00:01.5>x"
        assertEquals(2, parseLyrics("$enhanced\n[00:01]Bo<00:01.7>x").lines.size)
        assertEquals(2, parseLyrics("$enhanced\n[00:01]Ci<00:01.7>rcle").lines.size)
        assertEquals(2_000L, parseLyrics("$enhanced\n$enhanced<00:02>").lines.single().sungUntilMs)
        val chorus = parseLyrics("$plain\n[1000,3000]Circle\n$first\n[1000,3000]<0,500>Square")
        assertEquals(listOf("Circle", "Box", "Square"), chorus.lines.map { it.text })
        assertTrue(chorus.lines.all { it.translation.isEmpty() })
    }

    @Test fun overlappingWordsKeepTheClockAndInterludeAtTheLatestActualEnd() {
        val parsed = parseLyrics("[1000,9000]<100,4500>A<600,200>B<900,0>C\n[00:30]D")
        val line = parsed.lines.first()
        assertEquals(1_900L, line.words.last().endMs)
        assertEquals(5_600L, line.lastWordEndMs)
        assertEquals(5_600L, line.sungUntilMs)
        assertNull(parsed.rows.interval(5_599, 0, 0))
        assertEquals(5_600L, parsed.rows.interval(5_600, 0, 0)?.startMs)
        assertNull(parsed.lines.last().lastWordEndMs)
        assertEquals(1_800L, line.copy(words = listOf(line.words[1])).lastWordEndMs)
        assertEquals(10_000L, line.copy(words = emptyList()).sungUntilMs)
    }
}
