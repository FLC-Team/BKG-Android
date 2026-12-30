package cn.flc.bk

import cn.flc.bk.player.QueueLibraryAction
import cn.flc.bk.player.QueueLibraryAction.*
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.AccountPlaylist

class SongFavoriteTest {
    private val hash = "a1".repeat(16)
    private val song = Track("kg:$hash:11:9", "样本", hash = hash, audioId = "11", albumId = "9")
    private val first = song.copy(fileId = "77").asPlaylistRow()
    private val second = song.copy(fileId = "80").asPlaylistRow()
    private val target = AccountPlaylist("11", "22", "11", "fixture", "我喜欢", "", "favorite", true, true, false)
    private val account = AccountMusic(lists = listOf(target), loaded = true, heartId = "22")
    private val reads = MutableStateFlow(LibraryRead(emptyList<Track>()))
    private val writes = LocalFavoriteWrites()
    private val events = mutableListOf<Pair<Track, QueueLibraryAction>>()
    private var current = true
    private fun source(
        music: AccountMusic? = null, offline: Boolean = false,
        local: LibraryRead<List<Track>> = reads.value
    ) = SongFavorites(QueueCollection(local, music, offline), music != null, writes, { current }) { song, action ->
        events += song to action
    }

    @Test fun accountHeartAndLocalShelfHaveIndependentIntentsEvenForTheSameRecording() {
        val liked = LibraryRead(listOf(song))
        val signed = source(account, local = liked)
        assertEquals(LikeCloud, signed.heart(first, false).action)
        assertEquals(UnlikeLocal, signed.heart(first, true).action)
        val active = source(account.copy(hearts = listOf(second), hashes = setOf(hash)))
        assertEquals(UnlikeCloud, active.heart(first, false).action)
        assertEquals(LikeLocal, active.heart(first, true).action)
        assertEquals(LikeLocal, active.heart(Track("local:1", "本地", uri = "content://fixture/1"), false).action)
        assertEquals(LikeLocal, active.heart(Track("cloud:1", "云盘", cloudAudioId = "1"), false).action)
        assertEquals(UnlikeLocal, source(offline = true, local = liked).heart(second, false).action)
        val shown = active.heart(first, false)
        active.submit(first, false, shown)
        assertEquals(listOf(first to UnlikeCloud), events)
        current = false
        active.submit(first, false, shown)
        assertEquals(1, events.size)
    }

    @Test fun onlyAConfirmedCloudChangeAfterTheInFlightReceiptPulses() {
        val memory = ConfirmedHeart()
        fun show(value: AccountMusic): Boolean {
            val heart = source(value).heart(first, false)
            return memory.changed(heart).also { memory.record(heart) }
        }
        val receipt = PlaylistCheck(ChangeType.ADD, "22", setOf(hash))
        val saved = account.copy(hearts = listOf(second), hashes = setOf(hash))
        assertFalse(show(account))
        assertFalse(show(account.copy(busy = true, pending = receipt)))
        assertFalse(show(saved.copy(busy = true, pending = receipt)))
        assertTrue(show(saved))
        assertFalse(show(saved.copy(pending = receipt)))
        assertFalse(show(account))
    }

    @Test fun unavailableOrUnverifiedMembershipNeverFallsBackToTheOtherStore() {
        val readOnly = target.copy(canEdit = false)
        for (blocked in listOf(
            source(account, offline = true),
            source(account.copy(loaded = false)),
            source(account.copy(heartId = null)),
            source(account.copy(lists = listOf(readOnly))),
            source(account.copy(busy = true)),
            source(account.copy(pending = PlaylistCheck(ChangeType.DELETE, "7")))
        )) {
            val shown = blocked.heart(first, false)
            assertNull(shown.action)
            blocked.submit(first, false, shown)
            assertEquals(LikeLocal, blocked.heart(first, true).action)
        }
        assertNull(source(account).heart(song.copy(hash = null), false).action)
        assertNull(source(account).heart(song.copy(title = " "), false).action)
        assertNull(source(account).heart(song.copy(title = "字".repeat(1001)), false).action)
        val unknownId = account.copy(heartId = "0", lists = listOf(target.copy(listId = "0")))
        assertNull(source(unknownId).heart(first, false).action)
        val noFile = account.copy(hearts = listOf(song), hashes = setOf(hash))
        assertEquals(SongFavorites.Heart(true, null, "已喜欢，云端收藏只读"), source(noFile).heart(first, false))
        assertNull(source().heart(song.copy(id = "restricted:1"), false).action)
        assertNull(source(local = LibraryRead()).heart(song, true).action)
        val failure = LibraryRead(listOf(song), LibraryIssue("本机喜欢", true))
        assertNull(source(local = failure).heart(first, false).action)
        assertEquals(LikeCloud, source(account, local = failure).heart(first, false).action)
        assertTrue(events.isEmpty())
    }

    @Test fun duplicateOccurrencesStayBlockedUntilRoomPublishesTheExpectedChange() = runBlocking {
        val before = source()
        val stale = before.heart(second, false)
        val committed = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            writes.run(first.recordingId, false, reads) { committed.await() }
        }
        assertTrue(writes.pending(second.recordingId))
        writes.run(second.recordingId, false, reads) { fail("Duplicate write") }
        before.submit(second, false, stale)
        committed.complete(Unit)
        yield()
        reads.value = LibraryRead(listOf(Track("other", "另一首")))
        yield()
        assertTrue(writes.pending(second.recordingId))
        assertNull(before.heart(second, false).action)
        assertTrue(events.isEmpty())
        reads.value = LibraryRead(listOf(song))
        withTimeout(1_000) { job.join() }
        assertFalse(writes.pending(first.recordingId))
        assertEquals(UnlikeLocal, source().heart(second, false).action)
        source().submit(second, false, stale)
        assertTrue(events.isEmpty())
    }

    @Test fun failureAndCancellationReleasePendingWithoutAnOptimisticChange() = runBlocking {
        val id = song.recordingId
        val failed = runCatching { writes.run(id, false, reads) { error("synthetic") } }
        assertTrue(failed.isFailure)
        assertFalse(writes.pending(id))
        val job = launch(start = CoroutineStart.UNDISPATCHED) { writes.run(id, false, reads) {} }
        assertTrue(writes.pending(id))
        job.cancelAndJoin()
        assertFalse(writes.pending(id))
        assertEquals(LikeLocal, source().heart(song, false).action)
    }
}
