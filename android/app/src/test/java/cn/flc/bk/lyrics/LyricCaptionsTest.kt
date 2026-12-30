package cn.flc.bk.lyrics

import cn.flc.bk.RestoreResult
import org.junit.Assert.*
import org.junit.Test

class LyricCaptionsTest {
    @Test fun controlsDependOnActualAnnotationsAcrossTheWholeVersion() {
        fun fields(timeline: LyricTimeline) = CaptionField.entries.filter { it.present(timeline.rows) }
        assertTrue(fields(parseLyrics("[00:01]白色卡片")).isEmpty())
        assertTrue(fields(LyricTimeline(listOf(LyricLine(0, "标签", reading = "  ", translation = "\t")))).isEmpty())
        val translated = parseLyrics("[00:00]色卡\n[00:02]蓝\n[00:02]blue")
        assertEquals(listOf(CaptionField.TRANSLATION), fields(translated))
        val annotated = parseLyrics("""[language:{"content":[{"type":0,"lyricContent":[[],["lǜ"]]}]}]
            [00:01]色卡
            [00:02][00:09]绿""")
        assertEquals(listOf(CaptionField.READING), fields(annotated))
        assertEquals(3, annotated.rows.size)
        assertEquals(CaptionField.entries, fields(LyricTimeline(translated.lines + annotated.lines)))
    }

    @Test fun provisionalCaptionChangesPreserveCalibrationAndUnrelatedEditsUntilPublication() {
        val line = LyricLine(1000, "绿", translation = "green", reading = "lǜ")
        val settings = LyricSettings(offset = -250, reading = false, size = 20, wheel = true)
        val loaded = LoadedLyrics(LyricTimeline(listOf(line)), "fixture", settings, 9)
        val edit = CaptionEdit(CaptionField.READING, true)
        assertEquals(listOf("lǜ", "green"), line.captions(edit.preview(settings)))
        val concurrent = settings.copy(offset = 150, translation = false, size = 32)
        assertEquals(concurrent.copy(reading = true), edit.preview(concurrent))
        assertEquals(listOf("lǜ"), line.captions(edit.preview(concurrent)))
        for (failure in listOf(RestoreResult.REVERTED, RestoreResult.INCOMPLETE)) {
            val failed = edit.copy(result = failure, revision = 8)
            assertTrue(failed.failed)
            assertFalse(failed.confirmed(loaded))
        }
        val committed = edit.copy(result = RestoreResult.SAVED, revision = 10)
        assertFalse(committed.confirmed(loaded))
        assertTrue(committed.confirmed(loaded.copy(settings = edit.preview(settings), settingsRevision = 10)))
        // A later import or an edit in a second window supersedes this pane's local preview.
        assertTrue(committed.confirmed(loaded.copy(settings = concurrent, settingsRevision = 11)))
        assertEquals(listOf("green"), line.captions(loaded.settings))
    }
}
