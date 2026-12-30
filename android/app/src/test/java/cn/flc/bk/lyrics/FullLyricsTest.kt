package cn.flc.bk.lyrics

import org.junit.Assert.*
import org.junit.Test

class FullLyricsTest {
    private val timeline = LyricTimeline(listOf(LyricLine(0, "合成一"), LyricLine(900, "合成二")))
    private val value = LoadedLyrics(timeline, "sample", LyricSettings(blurEnabled = false),
        settingsRevision = 4, display = LyricDisplay(timeline))

    @Test fun anInstrumentalNoticeClearsTheTimelineAndOnlyRealFailuresCanRetry() {
        val page = FullLyrics()
        val reader = page.open()
        reader.confirm(LyricDocument("sample", timeline, online = true)) { true }
        reader.publish(value, null)
        val notice = LyricUnavailable("纯音乐，请欣赏", instrumental = true)
        assertTrue(reader.publish(null, notice))
        assertNull(page.loaded)
        assertFalse(page.confirmed())
        page.retry()
        assertSame(notice, page.notice)
        assertEquals(0, page.attempt)
        reader.publish(null, LyricUnavailable("暂无匹配歌词"))
        page.retry()
        assertNull(page.notice)
        assertEquals(1, page.attempt)
        assertFalse(reader.publish(null, notice))
    }

    @Test fun onlyAnExistingVerifiedReaderCanSurviveTheCover() {
        for (online in listOf(true, false)) {
            val page = FullLyrics()
            assertFalse(page.wants(false, false, 4))
            assertFalse(page.wants(true, true, 4))
            val reader = page.open()
            assertFalse(page.wants(false, false, 4))
            var valid = true
            reader.confirm(LyricDocument("sample", timeline, online, privateCopy = !online)) { valid }
            reader.publish(value, null)
            repeat(20) {
                assertTrue(page.wants(false, false, 4))
                assertTrue(page.wants(true, false, 4))
                assertSame(value, page.loaded)
                assertTrue(page.canFade(4))
                assertFalse(page.canFade(5))
            }
            assertFalse(page.wants(false, false, 5))
            valid = false
            assertFalse(page.canFade(4))
            assertFalse(page.wants(false, false, 4))
            reader.close()
            assertNull(page.open().hint)
        }
    }

    @Test fun externalContentIsAlwaysCheckedAndOnlyReusesTheParseAfterTheDigestMatches() {
        fun input(text: String): LyricInput {
            val (version, content) = readLyricFile(text.byteInputStream())
            return LyricInput(version, content)
        }
        fun LyricInput.key() = lyricOffsetKey("account:recording", version)
        val first = input("[00:00.00]合成甲")
        val doc = first.checkedDocument(first.key(), null, null) as LyricDocument
        val page = FullLyrics()
        val reader = page.open()
        reader.confirm(doc) { true }
        reader.publish(value.copy(offsetKey = doc.offsetKey), null)
        assertFalse(page.canFade(4))
        assertFalse(page.wants(false, false, 4))
        reader.close()
        assertNull(page.loaded)
        val resumed = page.open()
        assertSame(doc, resumed.hint)
        assertFalse(page.confirmed())
        val same = input("[00:00.00]合成甲")
        assertSame(doc, same.checkedDocument(same.key(), null, resumed.hint))
        val changed = input("[00:00.00]合成乙")
        assertNotSame(doc, changed.checkedDocument(changed.key(), null, resumed.hint))
        assertNotSame(doc, same.checkedDocument(lyricOffsetKey("other", same.version), null, resumed.hint))
        assertNotSame(doc, LyricInput(same.version, same.text, privateCopy = true)
            .checkedDocument(same.key(), doc, resumed.hint))
        resumed.publish(null, LyricUnavailable("读取失败"))
        assertNull(page.loaded)
        page.retry()
        assertNull(page.open().hint)
    }

    @Test fun aCheckOrMaskWithdrawsTextAndARetiredReaderCannotReplaceTheNewVersion() {
        val page = FullLyrics()
        val old = page.open()
        old.confirm(LyricDocument("sample", timeline, privateCopy = true)) { true }
        old.publish(value, null)
        old.publish(null, null)
        assertTrue(page.loaded!!.timeline.lines.isEmpty())
        assertNull(page.loaded!!.display)
        assertEquals(value.offsetKey, page.loaded!!.offsetKey)
        assertFalse(page.current(4))
        page.clear()
        val next = page.open()
        val fresh = value.copy(offsetKey = "fresh")
        next.confirm(LyricDocument("fresh", timeline, online = true)) { true }
        next.publish(fresh, null)
        old.confirm(LyricDocument("sample", timeline)) { false }
        assertFalse(old.publish(value, null))
        assertFalse(old.publish(null, LyricUnavailable("迟到错误")))
        old.close()
        assertSame(fresh, page.loaded)
        assertNull(page.notice)
        assertTrue(page.current(4))
        page.clear()
        assertFalse(page.current(4))
        assertNull(page.open().hint)
    }
}
