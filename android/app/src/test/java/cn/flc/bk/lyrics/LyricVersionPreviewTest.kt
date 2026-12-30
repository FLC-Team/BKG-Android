package cn.flc.bk.lyrics

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.runBlocking

/** Local synthetic versions only. The tests never resolve an automatic lyric or play media. */
class LyricVersionPreviewTest {
    @get:Rule val folder = TemporaryFolder()
    private val annotated =
        """[language:{"content":[{"type":0,"lyricContent":[["a","b"]]},{"type":1,"lyricContent":[["样本译文"]]}]}]""" +
            "\n[offset:100]\n[2100,900]<0,200>方<200,300>形"

    @Test fun boundPreviewUsesThePlayersVersionKeyAndRecalculatesFromOriginalTime() = runBlocking {
        val book = LyricBook("synthetic", false).add("第一版", annotated).add("第二版", "[00:03]圆形")
        val first = book.versions.first()
        val input = LyricInput(first.offsetVersion, first.text())
        val scope = "owner-a:recording-a"
        val preview = LyricVersionPreview.saved(book, first.id, input, scopedId = scope)
        val key = lyricOffsetKey(scope, first.offsetVersion)
        assertEquals(key, preview.offsetKey)
        assertNotEquals(lyricOffsetKey(scope, book.versions.last().offsetVersion), key)
        for (other in listOf("owner-b:recording-a", "owner-a:recording-b")) {
            assertNotEquals(LyricVersionPreview.saved(book, first.id, input, scopedId = other).offsetKey, key)
        }
        val earlier = preview.render(LyricSettings(offset = 150))
        val later = earlier.render(LyricSettings(offset = -250))
        val reset = later.render(LyricSettings(offset = 0))
        assertEquals("00:01.850 · 逐字", earlier.piece(0).heading)
        assertEquals("00:02.250 · 逐字", later.piece(0).heading)
        assertEquals("00:02.000 · 逐字", reset.piece(0).heading)
        assertEquals(reset.piece(0).heading, preview.piece(0).heading)
        for (page in listOf(preview, earlier, later, reset)) {
            assertEquals(key, page.offsetKey)
            assertEquals(first.id, page.confirm(book, null))
            assertEquals("方形", page.piece(0).text)
        }
        assertEquals(annotated, first.text())
        assertNotEquals(first.id, book.selected)
    }

    @Test fun legacyFileUsesItsOwnByteVersionButAnUnsavedDraftAlwaysStartsAtZero() = runBlocking {
        val scope = "owner-a:recording-a"
        val book = LyricBook("synthetic", linked = true)
        val (version, text) = readLyricFile(annotated.byteInputStream())
        val linked = LyricVersionPreview.saved(book, LINKED_LYRIC, LyricInput(version, text), scopedId = scope)
        val draft = LyricVersionPreview.edited("草稿", "", text)
        val settings = LyricSettings(offset = 800)
        val view = linked.render(settings)
        assertEquals(lyricOffsetKey(scope, version), view.offsetKey)
        assertEquals(500, view.offset)
        assertEquals("00:01.500 · 逐字", view.piece(0).heading)
        assertEquals(LINKED_LYRIC, view.confirm(book, version))
        assertThrows(LyricProblem::class.java) { view.confirm(book, "different") }
        val unsaved = draft.render(settings)
        assertNull(unsaved.offsetKey)
        assertEquals(0, unsaved.offset)
        assertEquals("00:02.000 · 逐字", unsaved.piece(0).heading)
    }

    @Test fun processingIsReversibleForPreviewsAndCannotAlterTheSelectedVersion() = runBlocking {
        val source = annotated.replace("样本译文", "滚蛋").replace("方", "da").replace("形", "mn")
        val book = LyricBook("synthetic", false).add("第一版", source).add("第二版", "[00:03]圆形")
        val copy = book.versions.first()
        val preview = LyricVersionPreview.saved(book, copy.id, LyricInput(copy.offsetVersion, copy.text()), 150)
        val draft = LyricVersionPreview.edited("未保存", "", source)
        for (page in listOf(preview, draft)) {
            fun LyricVersionPreview.texts() = List(size) { piece(it).text }
            val masked = page.render(LyricSettings())
            assertEquals(listOf("****", "**", "a b"), masked.texts())
            assertEquals(page.piece(0).heading, masked.piece(0).heading)
            assertEquals(page.summary, masked.summary)
            assertEquals(listOf("damn", "滚蛋", "a b"), page.texts())
            assertEquals(page.texts(), masked.render(LyricSettings(showProfanity = true)).texts())
            if (page.draft) assertThrows(LyricProblem::class.java) { masked.confirm(book, null) }
            else assertEquals(copy.id, masked.confirm(book, null))
        }
        assertEquals(source, copy.text())
        assertNotEquals(copy.id, book.selected)
    }

    @Test fun inspectingAnotherCopyReadsItsTimingAndAnnotationsWithoutChangingTheBook() {
        val store = LyricStore(folder.root, "sample", "row")
        val first = store.read(false).add("导入", annotated)
        val book = store.write(first.add("另一版", "[00:01]三角形")) {}
        val item = book.versions.first()
        val preview = LyricVersionPreview.saved(book, item.id, LyricInput(item.offsetVersion, item.text()), 150)
        assertFalse(preview.draft)
        assertFalse(preview.inUse)
        assertEquals(1, preview.lines)
        assertEquals("共 1 句 · 逐字 1 句 · 翻译 1 句 · 音译 1 句", preview.summary)
        assertEquals("00:01.850 · 逐字", preview.piece(0).heading)
        assertEquals(listOf("方形", "样本译文", "a b"), List(preview.size) { preview.piece(it).text })
        assertEquals(listOf("", "翻译", "音译"), List(preview.size) { preview.piece(it).label })
        assertNull(preview.piece(1).heading)
        val stillSaved = store.read(false)
        assertEquals(book.revision, stillSaved.revision)
        assertEquals(book.selected, stillSaved.selected)
        assertEquals(annotated, stillSaved.versions.first().text())
        assertEquals(first.selected, preview.confirm(stillSaved, null))
        assertEquals(book.selected, store.read(false).selected)
        val revised = store.write(stillSaved.select(item.id)) {}
        assertThrows(LyricProblem::class.java) { preview.confirm(revised, null) }
    }

    @Test fun legacyPreviewRequiresTheSameDocumentOwnerAndRecordingAtConfirmation() {
        val book = LyricBook("owner-a/record-a", linked = true)
        val (hash, text) = readLyricFile(annotated.byteInputStream())
        val preview = LyricVersionPreview.saved(book, LINKED_LYRIC, LyricInput(hash, text), -800)
        assertTrue(preview.inUse)
        assertEquals(-500, preview.offset)
        assertEquals("00:02.500 · 逐字", preview.piece(0).heading)
        assertEquals(LINKED_LYRIC, preview.confirm(book, hash))
        for (changed in listOf(null, lyricDigest((text + " ").toByteArray()))) {
            assertThrows(LyricProblem::class.java) { preview.confirm(book, changed) }
        }
        for (other in listOf(book.copy(key = "owner-b/record-a"), book.copy(key = "owner-a/record-b"),
            book.remove(LINKED_LYRIC))) {
            assertThrows(LyricProblem::class.java) { preview.confirm(other, hash) }
        }
    }

    @Test fun automaticOrMismatchedSourcesCannotBecomePreviews() {
        val book = LyricBook("scope", linked = true).add("本机", annotated)
        val version = book.versions.single()
        val input = LyricInput(version.offsetVersion, annotated)
        for (id in listOf(AUTOMATIC_LYRIC, "missing")) {
            assertThrows(LyricProblem::class.java) { LyricVersionPreview.saved(book, id, input, 0) }
        }
        for (id in listOf(version.id, LINKED_LYRIC)) {
            val online = LyricInput(version.offsetVersion, annotated, online = true)
            assertThrows(LyricProblem::class.java) { LyricVersionPreview.saved(book, id, online, 0) }
        }
        assertThrows(LyricProblem::class.java) {
            LyricVersionPreview.saved(book, version.id, LyricInput("different", annotated), 0)
        }
    }

    @Test fun retimedEditsPreviewTheExactSaveRulesButCannotSwitchTheActiveVersion() {
        val draft = LyricDraft(annotated, "合成数据")
        val changed = annotated.replace("2100,", "4100,")
        draft.text = changed
        val preview = LyricVersionPreview.edited(draft.label, draft.base, draft.text)
        assertTrue(preview.draft)
        assertTrue(preview.languageReset)
        assertEquals("00:04.000 · 逐字", preview.piece(0).heading)
        assertEquals(1, preview.size)
        assertEquals(changed, draft.text)
        assertEquals(annotated, draft.base)
        assertThrows(LyricProblem::class.java) { preview.confirm(LyricBook("scope", false), null) }
        val updated = changed.replace("样本译文", "另写译文")
        val replacement = LyricVersionPreview.edited("修改", annotated, updated)
        assertFalse(replacement.languageReset)
        assertEquals("另写译文", replacement.piece(1).text)
        for (broken in listOf("无时间标签", "[00:00]", "[00:01]不完整\u0000", "[00:01]" + "x".repeat(MAX_LYRIC_BYTES))) {
            assertThrows(LyricProblem::class.java) { LyricVersionPreview.edited("样本", "", broken) }
            assertThrows(LyricProblem::class.java) { LyricBook("scope", false).add("样本", broken, editing = true) }
        }
    }

    @Test fun longRepeatedLinesRemainReadableAcrossSurrogatePairsAndBlankMarkers() {
        val text = "x".repeat(383) + "😀" + "y".repeat(500)
        val source = "[00:05][00:01]$text\n[00:03]\n[00:07]末行\n[00:07]双语"
        val preview = LyricVersionPreview.edited("示例", "", source)
        assertEquals(3, preview.lines)
        val pieces = List(preview.size, preview::piece)
        assertEquals(listOf("00:01.000", "00:05.000", "00:07.000"), pieces.mapNotNull { it.heading })
        assertTrue(pieces.all { it.text.toByteArray().toString(Charsets.UTF_8) == it.text })
        assertEquals(text + text + "末行双语", pieces.joinToString("") { it.text })
        assertEquals("翻译", pieces.last().label)
    }

    @Test fun blankAnnotationsNeverExpandIntoPreviewParagraphsOnRepeatedLines() {
        val blank = " ".repeat(300_000)
        val language = """[language:{"content":[{"type":1,"lyricContent":[["$blank"]]}]}]"""
        val tags = (0 until 5000).joinToString("") { "[${it / 60}:${(it % 60).toString().padStart(2, '0')}]" }
        val preview = LyricVersionPreview.edited("合成数据", "", "$language\n${tags}x")
        assertEquals(5000, preview.size)
        assertEquals("共 5000 句", preview.summary)
        assertEquals("x", preview.piece(4999).text)
    }
}
