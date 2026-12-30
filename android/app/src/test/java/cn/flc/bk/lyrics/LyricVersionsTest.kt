package cn.flc.bk.lyrics

import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Synthetic timing labels only. Tests use private temporary files without an Android content resolver. */
class LyricVersionsTest {
    @get:Rule val folder = TemporaryFolder()
    private val lrc = "[00:01.00]示例甲\n[00:02.00]示例乙"
    private val krc = "[1000,900]<0,500>样本<500,400>一"
    private fun archive(owner: String = "guest", song: String = "local:example") =
        LyricStore(folder.root, owner, song)

    @Test fun automaticVersionsRoundTripWithoutReplacingManualChoicesOrCrossingAccounts() {
        val policy = LyricPolicy()
        val store = archive(song = "recording")
        val blank = store.read(false)
        val first = store.write(blank.online("12", lrc, false, policy)) {}
        val source = first.latestOnline!!
        assertEquals("12", source.offsetVersion)
        assertEquals(AUTOMATIC_LYRIC, first.selected)
        assertSame(first, first.online("12", lrc, true, policy))
        assertSame(first, first.online("13", krc, true, policy))
        assertSame(first, first.online("12", krc, true, policy.copy(autoUpdate = false)))
        val manual = first.select(source.id)
        assertSame(manual, manual.online("12", krc, true, policy))
        val edited = first.add("编辑", lrc, editing = true)
        assertSame(edited, edited.online("12", krc, true, policy))
        val updated = edited.select(AUTOMATIC_LYRIC).online("12", krc, true, policy)
        store.write(updated) {}
        val saved = store.read(false)
        assertEquals(3, saved.versions.size)
        assertEquals("12", saved.latestOnline!!.onlineId)
        assertEquals(krc, saved.latestOnline!!.text())
        assertNotEquals(source.offsetVersion, saved.latestOnline!!.offsetVersion)
        val latestKey = saved.latestOnline!!.offsetVersion
        store.write(saved.remove(source.id)) {}
        assertEquals(latestKey, store.read(false).latestOnline!!.offsetVersion)
        assertEquals(lrc, saved.version(source.id)!!.text())
        assertNull(archive(owner = "other", song = "recording").read(false).latestOnline)
        assertNull(archive(song = "other").read(false).latestOnline)
    }

    @Test fun savingADraftAfterAutoSaveOrRefreshKeepsBothCopiesAndSelectsTheEdit() {
        for (hasSavedVersion in listOf(false, true)) {
            val store = archive(song = "recording-$hasSavedVersion")
            val policy = LyricPolicy()
            if (hasSavedVersion) store.write(store.read(false).online("12", lrc, true, policy)) {}
            val opened = store.read(false)
            val draft = opened.add("草稿", "[00:03]编辑", editing = true)
            val refresh = store.write(store.read(false).online("12", krc, true, policy)) {}
            val latest = store.read(false)
            assertFalse(latest.matches(opened))
            store.write(latest.resolveWrite(opened, draft)) {}
            val saved = store.read(false)
            assertEquals(refresh.versions.map { it.id } + draft.selected, saved.versions.map { it.id })
            assertEquals(krc, saved.latestOnline!!.text())
            assertEquals(draft.selected, saved.selected)
            assertEquals("[00:03]编辑", saved.version(saved.selected)!!.text())
        }
    }

    @Test fun aStaleWriteCannotReplaceManualChangesOrBypassTheVersionLimit() {
        val store = archive()
        val policy = LyricPolicy()
        val opened = store.write(store.read(false).online("12", lrc, true, policy)) {}
        val edit = opened.add("草稿", lrc, editing = true)
        val refreshed = store.write(opened.online("12", krc, true, policy)) {}
        val first = opened.latestOnline!!.id
        for (conflict in listOf(refreshed.select(first), refreshed.remove(first),
            refreshed.add("本机导入", lrc).select(AUTOMATIC_LYRIC),
            refreshed.copy(key = "another-recording"), refreshed.copy(linked = true))) {
            assertThrows(LyricProblem::class.java) { conflict.resolveWrite(opened, edit) }
        }
        for (change in listOf(opened.remove(first), opened.select(first), opened.add("导入", lrc))) {
            assertThrows(LyricProblem::class.java) { refreshed.resolveWrite(opened, change) }
        }
        var full = refreshed
        for (index in full.versions.size until MAX_LYRIC_VERSIONS) {
            full = full.online("12", "[00:02]样本 $index", true, policy)
        }
        val problem = assertThrows(LyricProblem::class.java) { full.resolveWrite(opened, edit) }
        assertTrue(problem.message!!.contains("100"))
    }

    @Test fun matchingAndSavingRespectEachSwitchAndIndependentSettingsEdits() {
        val book = archive().read(false)
        val strict = LyricPolicy(exactOnly = true)
        assertSame(book, book.online("12", lrc, false, strict))
        assertSame(book, book.online("12", lrc, true, strict.copy(enabled = false)))
        assertSame(book, book.online("12", lrc, true, strict.copy(autoSave = false)))
        val saved = book.online("12", lrc, true, strict)
        assertNotNull(saved.latestOnline)
        assertNotSame(saved, saved.online("12", krc, false, strict.copy(autoSave = false)))
        assertThrows(LyricProblem::class.java) { book.online("bad", lrc, true, strict) }
        val initial = LyricSettings()
        val latest = initial.copy(library = LyricPolicy(autoUpdate = false))
        val draft = initial.copy(library = strict)
        assertEquals(strict.copy(autoUpdate = false), latest.applyEdits(initial, draft, false).library)
        assertEquals(latest, latest.applyEdits(initial, draft, true))
    }

    @Test fun legacyReadsDoNotWriteAndUnlinkSurvivesStalePreferences() {
        val store = archive()
        val old = store.read(linked = true)
        assertEquals(LINKED_LYRIC, old.selected)
        assertTrue(folder.root.list().orEmpty().isEmpty())
        val withCopy = store.write(old.add("导入", lrc)) {}
        assertTrue(withCopy.linked)
        assertEquals(LINKED_LYRIC, withCopy.select(LINKED_LYRIC).selected)
        val unlinked = store.write(withCopy.select(LINKED_LYRIC).remove(LINKED_LYRIC)) {}
        assertEquals(AUTOMATIC_LYRIC, unlinked.selected)
        val reopened = archive().read(linked = true)
        assertFalse(reopened.linked)
        assertEquals(AUTOMATIC_LYRIC, reopened.selected)
        assertEquals(lrc, reopened.versions.single().text())
        assertThrows(IllegalStateException::class.java) { reopened.select(LINKED_LYRIC) }
    }

    @Test fun repeatedImportsReuseContentWhileEditsKeepIndependentOffsets() {
        val first = archive().read(false).add("one", lrc)
        val imported = first.selected
        val both = first.add("two", krc)
        val duplicate = both.add("renamed", lrc)
        assertEquals(2, duplicate.versions.size)
        assertEquals(imported, duplicate.selected)
        val edited = duplicate.add("unchanged", lrc, editing = true)
        assertEquals(3, edited.versions.size)
        val scopedId = "guest:local:example"
        val initial = lyricOffsetKey(scopedId, edited.version(imported)!!.offsetVersion)
        val copy = lyricOffsetKey(scopedId, edited.version(edited.selected)!!.offsetVersion)
        assertNotEquals(initial, copy)
        val saved = archive().write(edited) {}
        assertEquals(saved.selected, archive().read(false).selected)
        val removed = saved.remove(imported)
        assertEquals(saved.selected, removed.selected)
        assertEquals(AUTOMATIC_LYRIC, removed.remove(saved.selected).selected)
        assertEquals(2, removed.versions.size)
        assertThrows(IllegalStateException::class.java) { removed.remove(AUTOMATIC_LYRIC) }
    }

    @Test fun changedTimeStructureDropsOnlyUnchangedLanguageMetadata() {
        val original = "[language:old]\r\n" + krc
        val textOnly = original.replace("样本", "标记")
        assertEquals(textOnly to false, editedLyric(original, textOnly))
        val shifted = original.replace("[1000,", "[1200,")
        val reset = editedLyric(original, shifted)
        assertTrue(reset.second)
        assertFalse(reset.first.contains("language:"))
        assertEquals(1_200L, parseLyrics(reset.first).lines.single().startMs)
        val replaced = shifted.replace("language:old", "language:new")
        assertEquals(replaced to false, editedLyric(original, replaced))
        val repeated = "[language:old]\n[00:01][00:02]样本"
        assertTrue(editedLyric(repeated, repeated.replace("[00:02]", "")).second)
    }

    @Test fun contentReadPreservesOriginalDigestAndRejectsBinaryOrOversizeFiles() {
        for (encoding in listOf(Charsets.UTF_8, charset("GB18030"))) {
            val bytes = lrc.toByteArray(encoding)
            val (version, text) = readLyricFile(bytes.inputStream())
            assertEquals(lrc, text)
            assertEquals(lyricDigest(bytes), version)
        }
        for (bad in listOf("krc1" + lrc, lrc + "\u0000", "X".repeat(MAX_LYRIC_BYTES + 1))) {
            assertThrows(IllegalStateException::class.java) { readLyricFile(bad.byteInputStream()) { null } }
        }
        val bytes = "krc1\u0000\u0001".toByteArray()
        val (version, raw) = readLyricFile(bytes.inputStream()) {
            assertArrayEquals(bytes, it)
            krc
        }
        assertEquals(lyricDigest(bytes), version)
        assertEquals(krc, raw)
        val book = archive().read(false)
        for (bad in listOf("", "未包含时间", "[00:80]无效", "[00:00]", "krc1\n" + lrc, "\uD800" + lrc)) {
            assertThrows(IllegalStateException::class.java) { book.add("bad", bad) }
        }
    }

    @Test fun capacityFailuresNeverEvictExistingCopies() {
        var book = archive().read(false)
        book = book.add("original", lrc)
        repeat(MAX_LYRIC_VERSIONS - 1) { book = book.add("v$it", lrc, editing = true) }
        assertThrows(IllegalStateException::class.java) { book.add("one more", krc) }
        assertEquals(MAX_LYRIC_VERSIONS, book.add("same", lrc).versions.size)
        val full = ByteArray(MAX_LYRIC_BYTES)
        val packed = book.copy(versions = List(MAX_LYRIC_BOOK_BYTES / MAX_LYRIC_BYTES) {
            LyricVersion("item$it", "样本", true, false, full)
        })
        assertThrows(IllegalStateException::class.java) { packed.add("one more", krc) }
        assertEquals(MAX_LYRIC_BOOK_BYTES, packed.versions.sumOf { it.content.size })
    }

    @Test fun invalidSecondFileOrCancelledPublicationLeavesPreviousSelectionIntact() {
        val store = archive()
        val previous = store.write(store.read(false).add("original", lrc)) {}
        assertThrows(IllegalStateException::class.java) {
            store.write(previous.add("first", krc).add("bad", "invalid")) {}
        }
        var validations = 0
        assertThrows(CancellationException::class.java) {
            store.write(previous.add("new", krc)) {
                if (++validations == 2) throw CancellationException("target changed")
            }
        }
        assertEquals(2, validations)
        val now = store.read(false)
        assertTrue(now.matches(previous))
        assertEquals(previous.selected, now.selected)
        assertEquals(1, now.versions.size)
        assertFalse(folder.root.walkTopDown().any { it.name.endsWith(".tmp") })
        val updated = store.write(now.select(AUTOMATIC_LYRIC)) {}
        assertFalse(updated.matches(previous))
        assertEquals(1, updated.versions.size)
    }

    @Test fun ownerAndRecordingCannotAddressAnotherBookEvenWithAPathLikeId() {
        val store = archive("../A", "content://document/example")
        val saved = store.write(store.read(false).add("folder/sample.lrc", lrc)) {}
        assertEquals("sample.lrc", saved.versions.single().label)
        val otherOwner = archive("../B", "content://document/example")
        val otherSong = archive("../A", "content://document/other")
        for (other in listOf(otherOwner, otherSong)) {
            assertTrue(other.read(false).versions.isEmpty())
            assertFalse(other.read(false).matches(saved))
            assertThrows(IllegalArgumentException::class.java) { other.write(saved) {} }
        }
        val file = folder.root.walkTopDown().single { it.isFile }
        assertEquals(File(folder.root, "lyric-library"), file.parentFile)
        assertTrue(file.name.matches(Regex("[0-9a-f]{64}\\.bkl")))
    }

    @Test fun tamperedOrTruncatedRecordsAreNeverTreatedAsMissing() {
        val store = archive()
        store.write(store.read(false).add("sample", krc)) {}
        val file = folder.root.walkTopDown().single { it.isFile }
        val bytes = file.readBytes()
        val damaged = bytes.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        for (bad in listOf(damaged, bytes.copyOf(10), bytes + 0.toByte())) {
            file.writeBytes(bad)
            assertThrows(IllegalStateException::class.java) { store.read(true) }
            assertArrayEquals(bad, file.readBytes())
        }
    }
}
