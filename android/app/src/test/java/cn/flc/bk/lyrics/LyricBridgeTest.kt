package cn.flc.bk.lyrics

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LyricBridgeTest {
    private fun LyricTimeline.at(ms: Long, offset: Int = 0) = rows.interval(ms, activeIndex(ms, offset), offset)

    @Test fun plainLongGapKeepsThreeSecondsOfSingingAndHonorsBothOffsets() = runBlocking {
        val source = parseLyrics("[offset:100]\n[00:02]灯光\n[00:23]落座")
        val timeline = LyricDisplay(source).render("original", showProfanity = true)
        assertTrue(timeline.lines.all { it.words.isEmpty() })
        assertNull(timeline.at(4_699, 200))
        val bridge = requireNotNull(timeline.at(4_700, 200))
        assertEquals(4_700L, bridge.startMs)
        assertEquals(22_700L, bridge.endMs)
        assertEquals(18L, bridge.seconds)
        assertEquals(.5f, timeline.at(13_700, 200)!!.progress, .0001f)
        assertEquals(bridge, source.at(4_700, 200))
        assertEquals(5_100L, timeline.at(5_100, -200)!!.startMs)
        assertNull(timeline.at(22_700, 200))
        assertNull(timeline.at(70_000))
    }

    @Test fun aShortReplyCannotStartEitherInterludeOverAHeldVoice() {
        val timeline = parseLyrics("[1000,6000]<0,6000>甲\n[2000,500]<0,500>乙\n[30000,500]<0,500>丙")
        assertNull(timeline.screenFrame(6_899, 100, false).interval)
        assertEquals(6_900L, timeline.screenFrame(6_900, 100, false).interval!!.startMs)
        assertEquals(1, timeline.screenFrame(3_000, 100, false).index)
        val settings = LyricSettings(offset = 100)
        assertEquals(FloatingFrame(1), timeline.floatingFrame(6_899, settings))
        assertEquals(FloatingFrame(-1), timeline.floatingFrame(6_900, settings))
    }

    @Test fun neverCoverAnExplicitEndingOrInventSilenceAfterCredits() = runBlocking {
        assertNull(parseLyrics("[00:00]灯光\n[00:20]落座").at(8_000))
        assertNull(parseLyrics("[00:00]作詞：测试\n[00:26]落座").at(8_000))
        assertNull(parseLyrics("[00:00]灯光\n[00:28]编曲: 测试").at(8_000))
        val marked = LyricDisplay(parseLyrics("[00:01]灯光<00:09.00>\n[00:30]落座"))
            .render("original", showProfanity = true)
        assertNull(marked.floatingStep(8_800, LyricSettings(highlightWords = true)).started)
        assertNull(marked.at(8_800))
        assertEquals(9_000L, marked.at(10_000)!!.startMs)
        val blank = parseLyrics("[00:01]灯光\n[00:07]\n[00:30]落座")
        assertEquals(4_000L, blank.at(25_000)!!.startMs)
    }

    @Test fun strictTwentySecondThresholdAndOneSecondMinimumApplyToTimedLinesToo() {
        assertNull(parseLyrics("[00:20]图形").at(500, -500))
        assertEquals("前奏", parseLyrics("[00:20.001]图形").at(500, 500)!!.label)
        assertNull(parseLyrics("[0,500]图形\n[00:04]\n[00:20]色卡").at(5000))
        assertNull(parseLyrics("[0,19002]图形\n[00:20.001]色卡").at(19500))
        assertEquals(1L, parseLyrics("[0,19001]图形\n[00:20.001]色卡").at(19001)!!.seconds)
    }

    @Test fun missingClosingStampNeverStartsAnIntervalOverAuthoredWords() = runBlocking {
        val source = parseLyrics("[00:01]<00:01>甲<00:09>乙\n[00:24]丙")
        for (fullScreen in listOf(false, true)) {
            val timeline = LyricDisplay(source, fullScreen = fullScreen).render("original", showProfanity = true)
            assertNull(timeline.at(4_000))
            assertNull(timeline.at(9_000))
            assertNull(timeline.at(23_999))
            assertFalse(timeline.lines.first().hasKrcTiming)
            assertEquals(9_000L, timeline.lines.first().wordAt(9_000)!!.startMs)
        }
    }

    @Test fun threeMarksOpenAndCloseOnDecoderTimeOnly() {
        assertEquals(0f, bridgeOpening(-1, 8_000), 0f)
        assertEquals(.5f, bridgeOpening(400, 8_000), .0001f)
        assertEquals(1f, bridgeOpening(800, 8_000), 0f)
        assertEquals(.5f, bridgeOpening(7_400, 8_000), .0001f)
        assertEquals(0f, bridgeOpening(8_000, 8_000), 0f)
        assertEquals(0f, bridgeOpening(0, 0), 0f)
        assertEquals("00:03", bridgeClock(3))
        assertEquals("01:02", bridgeClock(62))
    }
}
