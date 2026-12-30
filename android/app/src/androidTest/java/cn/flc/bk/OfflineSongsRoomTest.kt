package cn.flc.bk

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** In-memory synthetic rows only. Neither file content nor a real account is accessed. */
@RunWith(AndroidJUnit4::class)
class OfflineSongsRoomTest {
    private val owner = "ab".repeat(32)
    private val hash = "ef".repeat(16)
    private val uri = "content://media/external/audio/media/7"
    private val file = Track("local:$uri", "合成文件", uri = uri)
    private val match = LocalIndexEntry(owner, file.id, hash, "a5".repeat(32), 2048)
    private val key = "$owner:sheet:USER:9"
    private fun song(audio: Int, fileId: Int, title: String = "合成条目"): Track =
        Track("kg:$hash:$audio:8", title, hash = hash, audioId = audio.toString(), albumId = "8",
            fileId = fileId.toString()).asPlaylistRow()

    private fun isolated(block: suspend Library.(LocalCandidates) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            with(db.library()) {
                save(listOf(Entry("local", 1, file)))
                replaceLocalIndex(owner, listOf(match)) { true }
                block(LocalCandidates(localIndex(owner).first()))
            }
        } finally {
            db.close()
        }
    }

    private suspend fun Library.directory(index: LocalCandidates, hearts: List<Track> = emptyList(), query: String = ""): OfflineResult {
        val lists = offlineLists(owner, offlineDirectory(owner).first())
        val hits = findOffline(owner, lists, query, ::offlineCredits)
        return OfflineResult(withLocalCounts(owner, hits, index), favorite = findFavorite(hearts, query, index))
    }

    @Test fun combinesPinnedAndOrdinarySnapshotsInSourceOrderWithoutChangingRecency() = isolated { index ->
        val hearts = listOf(song(103, 88), song(8, 52))
        val list = (1..513).map { song(514 - it, it) }
        saveAccountSheet(owner, "5", "喜欢", "", true, hearts)
        saveAccountSheet(owner, "7", "专辑", "", false, listOf(song(8, 1), song(512, 2)))
        saveAccountSheet(owner, "9", "合集", "", false, list)
        saveAccountSheet("guest", "9", "其他", "", false, list.take(2))
        val before = sheets(owner)
        val result = directory(index, hearts)
        val first = offlineSongs(owner, result, hearts, index) { true }
        assertEquals(513, first.total)
        assertTrue(first.hasNext)
        assertEquals(hearts + list.take(48), first.rows.map { it.track })
        assertTrue(first.rows.all { it.fileBytes == 2048L })
        assertEquals(listOf("我喜欢", "合集"), first.rows[0].sources)
        assertEquals(listOf("我喜欢", "合集", "专辑"), first.rows[1].sources)
        assertEquals(listOf("合集", "专辑"), first.rows[3].sources)
        val last = offlineSongs(owner, result, hearts, index, 11) { true }
        assertEquals(13, last.rows.size)
        assertFalse(last.hasNext)
        assertEquals(list.last(), last.rows.last().track)
        assertTrue(verifyOfflineSong(owner, first.rows[1], result, hearts, index) { true })
        assertEquals(before, sheets(owner))
        assertTrue(offlineSongBatch("guest", key, savedAt(key), "").isEmpty())
        assertTrue(offlineSongBatch(owner, "$owner:hearts", 7L, "").isEmpty())
        assertTrue(offlineSongBatch(owner, key, null, "").isEmpty())
        assertTrue(selectedOfflineEntries("guest", key, listOf(list.first().id)).isEmpty())
    }

    @Test fun aRetiredIndexOrSourceCannotAuthorizeAStaleClick() = isolated { index ->
        val a = song(17, 1, "样本")
        val b = song(17, 2)
        val rows = listOf(a, b)
        saveAccountSheet(owner, "9", "列表", "", false, rows)
        val result = directory(index, query = "样本")
        val song = offlineSongs(owner, result, emptyList(), index) { true }.rows.single()
        assertEquals(a, song.track)
        suspend fun valid() = verifyOfflineSong(owner, song, result, emptyList(), index) { true }
        assertTrue(valid())
        assertFalse(verifyOfflineSong("guest", song, result, emptyList(), index) { true })
        assertFalse(verifyOfflineSong(owner, song, result, emptyList(), index) { false })
        assertFalse(verifyOfflineSong(owner, song, directory(index), emptyList(), index) { true })
        assertFalse(verifyOfflineSong(owner, song, result, emptyList(), LocalCandidates(listOf(match))) { true })
        assertFalse(verifyOfflineSong(owner, song.copy(track = b), result, emptyList(), index) { true })
        replaceLocalIndex(owner, emptyList()) { true }
        assertFalse(valid())
        replaceLocalIndex(owner, listOf(match)) { true }
        assertTrue(valid())
        saveAccountSheet(owner, "9", "列表", "", false, rows)
        assertFalse(valid())
        val updated = directory(index)
        val selected = offlineSongs(owner, updated, emptyList(), index) { true }.rows.single()
        deleteEntry(key, b.id)
        assertFalse(verifyOfflineSong(owner, selected, updated, emptyList(), index) { true })
        assertTrue(runCatching { offlineSongs(owner, updated, emptyList(), index) { true } }
            .exceptionOrNull() is SnapshotChanged)
    }

    @Test fun pinnedListIsCheckedAgainstItsOwnSavedMetadataAndOriginalReference() = isolated { index ->
        val hearts = listOf(song(7, 4, "我喜欢的样本"))
        saveAccountSheet(owner, "8", "我喜欢", "", true, hearts)
        val result = directory(index, hearts)
        val row = offlineSongs(owner, result, hearts, index) { true }.rows.single()
        assertTrue(verifyOfflineSong(owner, row, result, hearts, index) { true })
        assertFalse(verifyOfflineSong(owner, row, result, hearts.toMutableList(), index) { true })
        saveAccountSheet(owner, "8", "我喜欢", "", true, listOf(hearts.single().copy(title = "另一条")))
        assertFalse(verifyOfflineSong(owner, row, result, hearts, index) { true })
        assertTrue(runCatching { offlineSongs(owner, result, hearts, index) { true } }.exceptionOrNull() is SnapshotChanged)
    }
}
