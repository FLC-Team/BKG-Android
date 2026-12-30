package cn.flc.bk.lyrics

import cn.flc.bk.player.Track
import cn.flc.bk.recordingId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Synthetic files and timing labels only. No active account, player or provider is required. */
class LyricTargetTest {
    @get:Rule val folder = TemporaryFolder()
    private val row = Track("kg:sample:3:4:entry:1", "条目一")
    private val duplicate = row.copy(id = "kg:sample:3:4:entry:2", title = "条目二")
    private val other = row.copy(id = "kg:sample:3:9:entry:1")
    private val owner = "demo"

    @Test fun onlyThePlayerFollowsPlaybackAndOpeningTheSameSongCreatesANewVisit() {
        val player = LyricTarget.playing(row)
        val menu = LyricTarget.fixed(row)
        assertTrue(player.followsPlayback)
        assertFalse(menu.followsPlayback)
        assertTrue(player.valid(owner, duplicate))
        assertTrue(menu.matches(duplicate))
        assertFalse(menu.matches(other))
        for (current in listOf(null, other)) {
            assertFalse(player.valid(owner, current))
            assertTrue(menu.valid(owner, current))
        }
        for (target in listOf(player, menu)) {
            assertTrue(target.active(owner, duplicate, target, true))
            assertFalse(target.active(owner, duplicate, target, false))
            assertFalse(target.active(owner, duplicate, null, true))
            assertFalse(target.active(owner, duplicate, LyricTarget.fixed(row), true))
            assertFalse(target.active(owner, duplicate, LyricTarget.playing(duplicate), true))
        }
    }

    @Test fun anonymousOrForeignCloudRowsAndUnavailableSlotsCannotBeOpened() {
        val own = row.copy(id = "cloud:demo:1:sample:2")
        assertTrue(LyricTarget.fixed(own).valid(owner, null))
        assertFalse(LyricTarget.fixed(own).valid("guest", null))
        assertFalse(LyricTarget.fixed(own).valid("dem", null))
        assertFalse(LyricTarget.fixed(row.copy(id = "cloud:guest:1:sample:2")).valid("guest", null))
        assertFalse(LyricTarget.fixed(row).valid("", null))
        for (id in listOf("", " ", "restricted:2:1", "cloud:different:1:sample:2")) {
            val track = row.copy(id = id)
            assertFalse(LyricTarget.fixed(track).valid(owner, row))
            assertFalse(LyricTarget.playing(track).valid(owner, track))
        }
    }

    @Test fun offQueueImportsEditsPreviewSwitchAndRemovalShareOneBookAcrossOccurrences() = runBlocking {
        val target = LyricTarget.fixed(row)
        var playing: Track? = null
        fun checkTarget() = check(target.active(owner, playing, target, true))
        val store = LyricStore(folder.root, owner, target.track.recordingId)
        val initial = store.read(false)
        val staged = initial.prepareCopies(listOf(1, 2, 1), ::checkTarget, { index ->
            playing = other
            "[00:01]测试 $index"
        }, { _, fallback -> fallback })
        assertEquals(2, staged.versions.size)
        assertEquals(staged.versions.first().id, staged.selected)
        assertTrue(store.read(false).versions.isEmpty())
        val imported = store.write(staged, ::checkTarget)
        val base = imported.versions.first()
        val (text, reset) = editedLyric(base.text(), "[00:03]测试 3")
        val edited = store.write(imported.add("修订", text, editing = true, reset = reset), ::checkTarget)
        val preview = LyricVersionPreview.saved(edited, base.id, LyricInput(base.offsetVersion, base.text()), 0)
        assertEquals(edited.selected, store.read(false).selected)
        val chosen = store.write(edited.select(preview.confirm(edited, null)), ::checkTarget)
        assertEquals(base.id, chosen.selected)
        assertEquals("[00:01]测试 1", chosen.version(base.id)?.text())
        store.write(chosen.remove(base.id), ::checkTarget)
        val reopened = LyricStore(folder.root, owner, duplicate.recordingId).read(false)
        assertEquals(AUTOMATIC_LYRIC, reopened.selected)
        assertEquals(text, reopened.version(edited.selected)?.text())
        assertTrue(LyricStore(folder.root, owner, other.recordingId).read(false).versions.isEmpty())
        assertTrue(LyricStore(folder.root, "another", row.recordingId).read(false).versions.isEmpty())
        assertSame(other, playing)
    }

    @Test fun lateDocumentsStopBeforeAnotherProviderCallAndStaleVisitsCannotPublish() = runBlocking {
        for (reason in listOf("close", "reopen", "relogin", "player changed")) {
            val target = if (reason == "player changed") LyricTarget.playing(row) else LyricTarget.fixed(row)
            var visit: LyricTarget? = target
            var current = row
            var loggedIn = true
            fun verify() {
                if (!target.active(owner, current, visit, loggedIn)) throw CancellationException()
            }
            val store = LyricStore(folder.root, owner, row.recordingId)
            val initial = store.read(false)
            val result = runCatching {
                initial.prepareCopies(listOf(1, 2), ::verify, { file ->
                    assertEquals(1, file)
                    when (reason) {
                        "close" -> visit = null
                        "reopen" -> visit = LyricTarget.fixed(duplicate)
                        "relogin" -> loggedIn = false
                        else -> current = other
                    }
                    "[00:01]样本"
                }, { _, _ -> error("Late document name query") })
            }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertThrows(CancellationException::class.java) {
                store.write(initial.add("已读取", "[00:01]测试"), ::verify)
            }
            assertTrue(store.read(false).versions.isEmpty())
        }
    }

    @Test fun cancelledProviderCannotPublishThePartiallyParsedBatch() = runBlocking {
        val book = LyricBook("sample", false)
        var returned = false
        var reads = 0
        val request = launch {
            val job = coroutineContext.job
            book.prepareCopies(listOf(1, 2, 3), {}, { file ->
                reads++
                "[00:01]示例 $file"
            }, { file, label ->
                if (file == 2) job.cancel()
                label
            })
            returned = true
        }
        request.join()
        assertTrue(request.isCancelled)
        assertFalse(returned)
        assertEquals(2, reads)
        assertTrue(book.versions.isEmpty())
    }
}
