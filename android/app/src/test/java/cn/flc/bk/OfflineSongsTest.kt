package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OfflineSongsTest {
    private val owner = "a".repeat(64)
    private val hash = "ab".repeat(16)
    private val index = LocalCandidates(listOf(LocalIndexEntry(owner, "local:test", hash, "b".repeat(64), 1)))
    private fun song(audio: Int, file: Int, title: String = "同名", album: Int = 8, key: String = hash) =
        Track("kg:$key:$audio:$album", title, audioId = audio.toString(), albumId = album.toString(),
            hash = key, fileId = file.toString()).asPlaylistRow()

    private val shelves = mutableListOf<OfflineList>()
    private val stored = mutableMapOf<String, List<Entry>>()
    private val batches = mutableListOf<Int>()
    private val selected = mutableListOf<String>()

    private fun save(key: String, title: String, rows: List<Track>) {
        if (key != "$owner:hearts") shelves += OfflineList(SavedSheet(key, title, "", 1200L), rows.size)
        stored[key] = rows.mapIndexed { i, song -> Entry(key, 1200L - i, song) }.sortedBy { it.track.id }
    }

    private suspend fun read(
        result: OfflineResult, hearts: List<Track> = emptyList(), page: Int = 1,
        current: () -> Boolean = { true }, afterRead: () -> Unit = {}
    ) = aggregateOfflineSongs(owner, result, hearts, index, page, current, { key, revision, after ->
        assertEquals(if (key == "$owner:hearts") null else 1200L, revision)
        val rows = stored.getValue(key).filter { it.track.id > after }.take(256)
        batches += rows.size
        afterRead()
        rows
    }, { ids ->
        selected += ids.values.flatten()
        OfflineSelection(shelves, stored["$owner:hearts"]?.size, ids.flatMap { (key, values) ->
            stored.getValue(key).filter { it.track.id in values }
        })
    })

    @Test fun pinnedFirstThenDirectoryOrderAndOriginalPositionsKeepDistinctRecordings() = runBlocking {
        val hearts = listOf(song(3, 1), song(2, 2))
        save("$owner:hearts", "我喜欢", hearts)
        save("$owner:sheet:PLAYLIST:42", "合辑", listOf(
            song(5, 50), song(5, 10), song(2, 12, key = hash.uppercase()), song(1, 11)
        ))
        save("$owner:sheet:RANK:3@2026-10-01", "榜单", listOf(song(3, 14), song(5, 70), song(1, 15, album = 9)))
        val rows = offlineLists(owner, shelves).map { it.copy(local = it.entries) }
        val result = read(OfflineResult(rows, favorite = findFavorite(hearts, "", index)), hearts)
        assertEquals(5, result.total)
        assertFalse(result.hasNext)
        assertEquals(listOf("1", "2", "50", "11", "15"), result.rows.map { it.track.fileId })
        assertEquals(listOf("我喜欢", "榜单 · 2026-10-01"), result.rows[0].sources)
        assertEquals(listOf("我喜欢", "合辑"), result.rows[1].sources)
        assertEquals(listOf("合辑", "榜单 · 2026-10-01"), result.rows[2].sources)
        assertEquals(listOf("合辑"), result.rows[3].sources)
    }

    @Test fun perShelfFiltersSkipInvalidAndNonMatchingRowsBeforeMerging() = runBlocking {
        val good = song(1, 12, "找我")
        val records = listOf(song(1, 11), good, good.copy(id = "cloud:test", cloudAudioId = "44"),
            good.copy(id = "restricted:14"), good.copy(id = "kg:$hash:1:8:entry:99"),
            good.copy(id = "local:item", uri = "content://sample/item"))
        save("$owner:sheet:ALBUM:7", "专辑", records)
        save("$owner:sheet:USER:8", "找我", listOf(song(2, 4)))
        val hits = offlineLists(owner, shelves)
        val result = read(OfflineResult(listOf(hits[0].copy(local = 1, filter = "找我"), hits[1].copy(local = 1))))
        assertEquals(listOf(good, song(2, 4)), result.rows.map { it.track })
        assertEquals(listOf("专辑"), result.rows.first().sources)
    }

    @Test fun thousandRowPageUsesBoundedReadsAndFetchesMetadataForOnlyItsFiftySongs() = runBlocking {
        val songs = (1..1001).map { song(1002 - it, it) }
        save("$owner:sheet:ALBUM:7", "一", songs)
        save("$owner:sheet:USER:3", "二", listOf(songs[500], songs[5]))
        val directory = OfflineResult(offlineLists(owner, shelves).map { it.copy(local = it.entries) })
        val page = read(directory, page = 11)
        assertEquals(listOf(256, 256, 256, 233, 2), batches)
        assertEquals(1001, page.total)
        assertTrue(page.hasNext)
        assertEquals(songs.subList(500, 550), page.rows.map { it.track })
        assertEquals(listOf("一", "二"), page.rows.first().sources)
        assertEquals(51, selected.size)
        val last = read(directory, page = 21)
        assertEquals(1, last.rows.size)
        assertFalse(last.hasNext)
        assertEquals(songs.last(), last.rows.single().track)
        assertTrue(runCatching { read(directory, page = 22) }.exceptionOrNull() is SnapshotChanged)
    }

    @Test fun changedAccountSelectionAndIncompletePagesCannotPublishPartialResults() = runBlocking {
        save("$owner:sheet:PLAYLIST:1", "列表", (1..256).map { song(it, it) })
        val hit = offlineLists(owner, shelves).single().copy(local = 256)
        val original = OfflineResult(listOf(hit))
        for (invalid in listOf(original.copy(loading = true), original.copy(counting = true),
            original.copy(problem = "异常"), OfflineResult(listOf(hit.copy(link = hit.link.copy(owner = "guest")))),
            OfflineResult(listOf(hit, hit)))) {
            assertTrue(runCatching { read(invalid) }.exceptionOrNull() is SnapshotChanged)
        }
        assertTrue(batches.isEmpty())
        var current = true
        assertTrue(runCatching { read(original, current = { current }) { current = false } }.exceptionOrNull() is SnapshotChanged)
        assertEquals(listOf(256), batches)
        assertTrue(runCatching { read(original) { throw CancellationException() } }.exceptionOrNull() is CancellationException)
        assertTrue(selected.isEmpty())
        assertTrue(runCatching { read(OfflineResult(listOf(hit.copy(local = 255)))) }.exceptionOrNull() is SnapshotChanged)
        shelves[0] = shelves[0].copy(entries = 255)
        assertTrue(runCatching { read(original) }.exceptionOrNull() is SnapshotChanged)
    }
}
