package cn.flc.bk.player

import cn.flc.bk.lyrics.LoadedLyrics
import cn.flc.bk.lyrics.LyricLine
import cn.flc.bk.lyrics.LyricSettings
import cn.flc.bk.lyrics.LyricTimeline
import org.junit.Assert.*
import org.junit.Test

class ScrubLyricsTest {
    private val lines = LyricTimeline(listOf(
        LyricLine(25_000, "方块", endMs = 26_000),
        LyricLine(52_000, "圆形"),
        LyricLine(58_000, "")
    ))
    private val loaded = LoadedLyrics(lines, "fixture", LyricSettings(offset = 250), 4)

    @Test fun scrubbingUsesTheDisplayedOffsetAndNextVocalLine() {
        val preview = ScrubLyrics(7)
        assertNull(preview.cue(25_000, 7, 4))
        preview.show(7, loaded)
        assertEquals("前奏 · 下一句 · 方块", preview.cue(24_749, 7, 4))
        assertEquals("当前句 · 方块", preview.cue(24_750, 7, 4))
        assertEquals("间奏 · 下一句 · 圆形", preview.cue(25_750, 7, 4))
        assertEquals("当前句 · 圆形", preview.cue(51_750, 7, 4))
        assertNull(preview.cue(57_750, 7, 4))
    }

    @Test fun checkingANewPermissionChangingStyleAndLeavingTheWindowRetireOldLines() {
        val preview = ScrubLyrics(7)
        preview.show(7, loaded)
        assertNull(preview.cue(25_000, 8, 4))
        assertNull(preview.cue(25_000, 7, 5))
        preview.discardStaleStyle(5)
        assertNull(preview.cue(25_000, 7, 4))
        preview.show(7, loaded.copy(settingsRevision = 5, settings = LyricSettings(offset = -250)))
        assertEquals("前奏 · 下一句 · 方块", preview.cue(25_000, 7, 5))
        preview.show(7, null)
        assertNull(preview.cue(25_000, 7, 5))
        preview.show(6, loaded)
        assertNull(preview.cue(25_000, 7, 4))
        preview.close()
        preview.show(7, loaded)
        assertNull(preview.cue(25_000, 7, 4))
    }

    @Test fun disabledAnnotationsStayHiddenAndLongCuesDoNotSplitSurrogatePairs() {
        val preview = ScrubLyrics(7)
        val translated = LyricLine(0, "", translation = "翻译", reading = "音译")
        val long = LyricLine(1_000, "x".repeat(191) + "😀" + "y".repeat(20_000))
        val source = loaded.copy(timeline = LyricTimeline(listOf(translated, long)))
        preview.show(7, source.copy(settings = LyricSettings(translation = false)))
        assertNull(preview.cue(0, 7, 4))
        preview.show(7, source.copy(settings = LyricSettings(translation = false, reading = true)))
        assertEquals("当前句 · 音译", preview.cue(0, 7, 4))
        preview.show(7, source)
        assertEquals("当前句 · 翻译", preview.cue(0, 7, 4))
        assertEquals("当前句 · " + "x".repeat(191) + "…", preview.cue(1_000, 7, 4))
    }

    @Test fun repeatedLongIndentationDoesNotHideTheFirstVisibleCharacter() {
        val preview = ScrubLyrics(7)
        val spaces = " ".repeat(160_000)
        val sentence = spaces + "立方体"
        val repeated = LyricTimeline(listOf(
            LyricLine(0, sentence),
            LyricLine(1_000, spaces, translation = sentence),
            LyricLine(2_000, sentence)
        ))
        preview.show(7, loaded.copy(timeline = repeated))
        repeat(60) {
            assertEquals("当前句 · 立方体", preview.cue(it % 3 * 1_000L, 7, 4))
        }
        preview.show(7, loaded)
        assertEquals("当前句 · 方块", preview.cue(24_750, 7, 4))
    }
}
