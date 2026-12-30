package cn.flc.bk.lyrics

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Synthetic text only. Online updates here operate on private in-memory copies. */
class LyricOnlineDetailTest {
    @get:Rule val folder = TemporaryFolder()
    private val policy = LyricPolicy()
    private val timed = "[1000,900]<50,250>Bo<430,310>x"
    private val plain = "[00:01]Box"
    private val translation = """[language:{"content":[{"type":1,"lyricContent":[["纸盒"]]}]}]"""
    private val reading = """[language:{"content":[{"type":0,"lyricContent":[["bo","x"]]}]}]"""
    private val rich = "$timed\n$translation\n$reading"

    @Test fun explicitKrcCaptionRepeatedAsPlainLrcKeepsTheTimedSourceActiveInEitherOrder() {
        val caption = "[00:01]纸盒"
        for (source in listOf("$rich\n$caption",
            "$caption\n$timed\n$translation\n$reading".replace("lyricContent\":[", "lyricContent\":[[],"))) {
            val timeline = parseLyrics("[offset:100]\n$source")
            val row = timeline.lines.single()
            assertEquals(row, timeline.lines[timeline.activeIndex(1_520, 0)])
            assertEquals("Box", row.text)
            assertEquals("纸盒", row.translation)
            assertEquals("bo x", row.reading)
            assertEquals(listOf(950L, 1_330L), row.words.map { it.startMs })
            assertEquals(1_640L, row.sungUntilMs)
        }
        val noWords = parseLyrics("[1000,900]Box\n$translation\n$caption").lines.single()
        assertEquals("Box", noWords.text)
        assertFalse(noWords.hasSourceWords)
    }

    @Test fun sameVersionEnhancedLrcCannotReplaceRealKrcTiming() {
        val enhanced = "[00:01]Bo<00:01.43>x<00:01.74>"
        val book = LyricBook("synthetic", false).online("7", enhanced, true, policy)
        val updated = book.online("7", timed, true, policy)
        assertEquals(timed, updated.latestOnline!!.text())
        assertSame(updated, updated.online("7", enhanced, true, policy))
    }

    @Test fun separateVoicesAndUnconfirmedCaptionsRemainIndependent() {
        for (extra in listOf("[00:01]纸箱", "[00:01.01]纸盒", "[1000,900]纸盒",
            "[00:01]纸<00:01.42>盒", "[00:01]纸盒\n" +
                """[language:{"content":[{"type":0,"lyricContent":[[],["zhi","he"]]}]}]""")) {
            assertEquals(2, parseLyrics("$rich\n$extra").lines.size)
        }
        assertEquals(2, parseLyrics("$timed\n[00:01]纸盒").lines.size)
        assertEquals(3, parseLyrics("$rich\n[00:01]纸盒\n[1000,900]<10,500>Desk").lines.size)
    }

    @Test fun fallbackCannotLoseWordsOrAnyCaptionButRevisedOriginalsAndCorrectionsStillUpdate() {
        val book = LyricBook("fixture", false).online("7", "$rich\n[00:03]Desk", true, policy)
        for (version in listOf(plain, "$plain\n$translation\n$reading", "$timed\n$reading",
            "$timed\n$translation", "$timed\n[00:01]纸盒")) {
            // A stronger second line cannot compensate for lost details in the first.
            val fallback = "$version\n[00:02]\n[3000,500]<0,400>Desk"
            assertSame("Fallback $version", book, book.online("7", fallback, true, policy))
        }
        val revised = "$plain\n[00:03]Chair"
        assertEquals(revised, book.online("7", revised, true, policy).latestOnline!!.text())
        val corrected = rich.replace("纸盒", "盒子") + "\n[00:03]Desk"
        val updated = book.online("7", corrected, true, policy)
        assertEquals(corrected, updated.latestOnline!!.text())
        assertSame(updated, updated.online("7", "$rich\n[00:03]Desk", true, policy))
    }

    @Test fun onlyAnUnambiguousSplitCaptionCanMatchAnAnnotatedOriginalDuringRefresh() {
        val book = LyricBook("sample", false).online("7", rich, true, policy)
        for (split in listOf("$timed\n[00:01]纸盒", "[00:01]纸盒\n$timed")) {
            assertEquals(2, parseLyrics(split).lines.size)
            assertSame(book, book.online("7", split, true, policy))
            val prior = LyricVersion(java.util.UUID.randomUUID().toString(), "简版",
                false, false, split.toByteArray(), "7")
            val legacy = book.copy(versions = book.versions + prior)
            val restored = legacy.online("7", rich, true, policy)
            assertSame(book.latestOnline, restored.latestOnline)
            assertEquals(split, restored.version(prior.id)!!.text())
        }
        for (additional in listOf("[00:01]新声部", "[00:02]纸盒", "[00:01]纸<00:01.4>盒",
            "[00:01]纸盒\n[1000,900]<0,300>Desk")) {
            val revision = "$timed\n$additional"
            val updated = book.online("7", revision, true, policy)
            assertEquals(revision, updated.latestOnline!!.text())
            assertEquals(rich, updated.versions.first().text())
        }
    }

    @Test fun recoveredHistoricalVersionKeepsManualSlotsKeysAndAConcurrentSaveAs() {
        val store = LyricStore(folder.root, "guest", "sample")
        val original = store.read(false).online("7", rich, true, policy)
        val first = original.latestOnline!!
        val edited = original.add("草稿", plain, editing = true)
        // Older builds could append a plain fallback after a rich copy of the same source.
        val fallback = LyricVersion(java.util.UUID.randomUUID().toString(), "后续副本",
            false, false, plain.toByteArray(), "7")
        store.write(edited.copy(selected = AUTOMATIC_LYRIC, versions = edited.versions + fallback)) {}
        val stale = store.read(false)
        val manual = stale.select(edited.selected)
        assertSame(manual, manual.online("7", rich, true, policy))
        assertSame(stale, stale.online("8", rich, true, policy))
        assertSame(stale, stale.online("7", rich, true, policy.copy(autoUpdate = false)))
        val draft = stale.add("另存", "[00:03]Sample", editing = true)
        store.write(stale.online("7", rich, true, policy)) {}
        val recovered = store.read(false)
        assertEquals(listOf(fallback.id, edited.selected, first.id), recovered.versions.map { it.id })
        assertEquals(AUTOMATIC_LYRIC, recovered.selected)
        assertEquals(first.offsetVersion, recovered.latestOnline!!.offsetVersion)
        assertEquals(fallback.offsetVersion, recovered.version(fallback.id)!!.offsetVersion)
        assertSame(recovered, recovered.online("7", plain, true, policy))
        assertSame(recovered, recovered.online("7", rich, true, policy))
        store.write(recovered.resolveWrite(stale, draft)) {}
        val saved = store.read(false)
        assertEquals(draft.selected, saved.selected)
        assertEquals("[00:03]Sample", saved.version(saved.selected)!!.text())
        assertEquals(plain, saved.version(edited.selected)!!.text())
        assertEquals(first.id, saved.latestOnline!!.id)
        assertEquals(fallback.id, saved.remove(first.id).latestOnline!!.id)
    }
}
