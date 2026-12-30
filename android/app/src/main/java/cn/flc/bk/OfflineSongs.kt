package cn.flc.bk

import cn.flc.bk.player.Track
import cn.flc.bk.player.queueRecording
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val OFFLINE_SONGS_PAGE_SIZE = 50

/** Source names are for display only. Identical titles never identify a shelf or a song. */
internal data class OfflineSong(
    val track: Track, val sources: List<String>, internal val proof: OfflineSongProof? = null,
    val fileBytes: Long? = null
)

internal data class OfflineSongs(val rows: List<OfflineSong>, val total: Int, val page: Int) {
    val hasNext get() = page.toLong() * OFFLINE_SONGS_PAGE_SIZE < total
}

internal data class OfflineOccurrence(val shelf: String, val id: String, val added: Long)

/** A dismissed page must not keep a retired login's entire index or favorite list alive. */
internal class OfflineSongProof(
    val owner: String, val directory: OfflineResult, candidates: LocalCandidates, hearts: List<Track>,
    val occurrences: List<OfflineOccurrence>
) {
    val index = WeakReference(candidates)
    val favorite = if (directory.favorite != null) WeakReference(hearts) else null
}

private data class SongShelf(
    val key: String, val label: String, val revision: Long?, val filter: CreditQuery, val local: Int
)

private fun requireUnchanged(ok: Boolean) {
    if (!ok) throw SnapshotChanged()
}

private suspend fun checkSongRequest(current: () -> Boolean) {
    currentCoroutineContext().ensureActive()
    requireUnchanged(current())
}

/** Preserve the filters attached to each card. A match on the shelf title has no track filter. */
private fun OfflineResult.songShelves(owner: String, hearts: List<Track>): List<SongShelf> = buildList<SongShelf> {
    requireUnchanged(localIndexOwner(owner) && !loading && !counting && problem == null)
    favorite?.let {
        val count = it.local ?: throw SnapshotChanged()
        requireUnchanged(owner != "guest" && hearts.size == it.entries && count in 0..it.entries)
        add(SongShelf("$owner:hearts", "我喜欢", null, CreditQuery(it.filter), count))
    }
    for (hit in hits) {
        val count = hit.local ?: throw SnapshotChanged()
        val link = hit.link
        requireUnchanged(link.owner == owner && link.key.snapshotKindFor(owner) == link.kind &&
            count in 0..hit.entries)
        val period = if (link.period.isEmpty()) "" else " · ${link.period}"
        add(SongShelf(link.key, link.card.title.ifBlank { link.kind.label } + period,
            hit.saved, CreditQuery(hit.filter), count))
    }
    requireUnchanged(map { it.key }.distinct().size == size)
}

private val occurrenceOrder = compareByDescending<OfflineOccurrence> { it.added }.thenBy { it.id }

/** SQLite seeks by the (shelf, id) primary key. Sort only matching occurrence references
 * by the original (added DESC, id) order. Keep the earliest occurrence in each shelf.
 */
private suspend fun SongShelf.matches(
    hearts: List<Track>, candidates: LocalCandidates, current: () -> Boolean,
    read: suspend (String, Long?, String) -> List<Entry>
): Map<String, OfflineOccurrence> {
    val pinned = if (revision == null) buildMap<String, Track> {
        hearts.forEachIndexed { index, track ->
            if (index % 256 == 0) checkSongRequest(current)
            if (track in candidates && filter.matches(track)) put(track.id, track)
        }
        requireUnchanged(size == local)
    } else null
    val first = HashMap<String, OfflineOccurrence>()
    var found = 0
    var after = ""
    while (true) {
        checkSongRequest(current)
        val rows = read(key, revision, after)
        checkSongRequest(current)
        requireUnchanged(rows.size <= 256)
        for (entry in rows) {
            val track = entry.track
            requireUnchanged(entry.shelf == key && track.id > after)
            after = track.id
            if (track !in candidates || !filter.matches(track)) continue
            if (pinned != null) requireUnchanged(pinned[track.id]?.stableMetadata() == track.stableMetadata())
            requireUnchanged(++found <= local)
            val recording = track.queueRecording
            val row = OfflineOccurrence(key, track.id, entry.added)
            val old = first[recording]
            if (old == null || occurrenceOrder.compare(row, old) < 0) first[recording] = row
        }
        if (rows.size < 256) break
    }
    requireUnchanged(found == local)
    return first
}

/** Re-read the selected primary keys and all relevant header revisions together. Restored
 * metadata goes through the same stable artwork and public-page checks as a normal shelf.
 */
private suspend fun OfflineResult.confirmSongs(
    shelves: List<SongShelf>, refs: Collection<List<OfflineOccurrence>>, candidates: LocalCandidates,
    current: () -> Boolean, read: suspend (Map<String, List<String>>) -> OfflineSelection
): Map<OfflineOccurrence, Track> {
    val inputs = shelves.associateBy { it.key }
    val selected = inputs.mapValues { mutableListOf<String>() }
    for (group in refs) for (row in group) selected.getValue(row.shelf).add(row.id)
    checkSongRequest(current)
    val saved = read(selected)
    checkSongRequest(current)
    val headers = saved.sheets.associateBy { it.saved.shelf }
    for (hit in hits) {
        if (hit.link.key !in inputs) continue
        val sheet = headers[hit.link.key] ?: throw SnapshotChanged()
        val link = sheet.saved.link(hit.link.owner) ?: throw SnapshotChanged()
        requireUnchanged(sheet.entries == hit.entries && sheet.saved.added == hit.saved &&
            link.key == hit.link.key && link.card.title == hit.link.card.title)
    }
    if (shelves.any { it.revision == null }) requireUnchanged(saved.hearts == favorite?.entries)
    val tracks = saved.entries.associateBy { OfflineOccurrence(it.shelf, it.track.id, it.added) }
    return buildMap {
        for (group in refs) {
            var recording: String? = null
            for (row in group) {
                val track = tracks[row]?.track ?: throw SnapshotChanged()
                requireUnchanged(track in candidates && inputs.getValue(row.shelf).filter.matches(track))
                if (recording == null) recording = track.queueRecording
                requireUnchanged(track.queueRecording == recording)
                put(row, track.stableMetadata())
            }
        }
    }
}

/** Occurrences are counted before de-duplication, just as in the directory. Only the visible
 * page retains track metadata. Elsewhere keep one recording key, not complete lists of songs.
 */
internal suspend fun aggregateOfflineSongs(
    owner: String, result: OfflineResult, hearts: List<Track>, candidates: LocalCandidates, page: Int,
    current: () -> Boolean, read: suspend (String, Long?, String) -> List<Entry>,
    confirm: suspend (Map<String, List<String>>) -> OfflineSelection
): OfflineSongs {
    require(page >= 1)
    checkSongRequest(current)
    val start = (page - 1L) * OFFLINE_SONGS_PAGE_SIZE
    val positions = start until start + OFFLINE_SONGS_PAGE_SIZE
    val shelves = result.songShelves(owner, hearts)
    val names = shelves.associate { it.key to it.label }
    val seen = HashSet<String>()
    val selected = LinkedHashMap<String, MutableList<OfflineOccurrence>>()
    for (shelf in shelves) {
        if (shelf.local == 0) continue
        val first = shelf.matches(hearts, candidates, current, read)
        // Shelves outside this page still contribute to the total and source names.
        val task = currentCoroutineContext()
        var comparisons = 0
        val ordered = if (seen.size > positions.last || seen.size.toLong() + first.size <= start) first.entries
        else first.entries.sortedWith { a, b ->
            if (++comparisons % 1024 == 0) task.ensureActive()
            occurrenceOrder.compare(a.value, b.value)
        }
        ordered.forEachIndexed { index, (recording, row) ->
            if (index % 256 == 0) checkSongRequest(current)
            if (seen.add(recording) && seen.size.toLong() - 1 in positions) {
                selected[recording] = mutableListOf()
            }
            selected[recording]?.add(row)
        }
    }
    requireUnchanged(page == 1 || start < seen.size)
    val tracks = result.confirmSongs(shelves, selected.values, candidates, current, confirm)
    val songs = selected.map { (recording, rows) ->
        val track = tracks.getValue(rows.first())
        requireUnchanged(track.queueRecording == recording)
        OfflineSong(track, rows.map { names.getValue(it.shelf) },
            OfflineSongProof(owner, result, candidates, hearts, rows), candidates.fileSize(track))
    }
    checkSongRequest(current)
    return OfflineSongs(songs, seen.size, page)
}

/** The caller supplies a thread-safe guard for login, visible query, index and favorite identity. */
internal suspend fun Library.offlineSongs(
    owner: String, result: OfflineResult, hearts: List<Track>, candidates: LocalCandidates,
    page: Int = 1, current: () -> Boolean
): OfflineSongs = withContext(Dispatchers.Default) {
    aggregateOfflineSongs(owner, result, hearts, candidates, page, current,
        { key, revision, after -> offlineSongBatch(owner, key, revision, after) },
        { ids -> offlineSelection(owner, ids) })
}

/** A click checks only the represented shelves. This does not grant access to a file or an
 * online stream. The local-only player still validates the current grant and actual bytes.
 */
internal suspend fun Library.verifyOfflineSong(
    owner: String, song: OfflineSong, result: OfflineResult, hearts: List<Track>,
    candidates: LocalCandidates, current: () -> Boolean
): Boolean = withContext(Dispatchers.Default) {
    val proof = song.proof ?: return@withContext false
    val hash = song.track.localMatchHash() ?: return@withContext false
    if (proof.owner != owner || proof.directory != result || proof.index.get() !== candidates ||
        proof.favorite != null && proof.favorite.get() !== hearts || !current()) return@withContext false
    try {
        val refs = proof.occurrences
        val keys = refs.mapTo(hashSetOf()) { it.shelf }
        val shelves = result.songShelves(owner, hearts).filter { it.key in keys }
        requireUnchanged(shelves.map { it.label } == song.sources && shelves.size == refs.size)
        val selected = result.confirmSongs(shelves, listOf(refs), candidates, current) { ids ->
            offlineSelection(owner, ids)
        }
        val live = LocalCandidates(indexedLocal(owner, hash))
        checkSongRequest(current)
        selected[refs.first()] == song.track && song.track in live
    } catch (_: SnapshotChanged) {
        false
    }
}
