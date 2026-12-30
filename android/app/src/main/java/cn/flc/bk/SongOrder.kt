package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The integer values are on-disk preferences. Older versions stored title and artist as 1 and 2. */
internal enum class SongOrder(val label: String, val code: Int) {
    Original("原始顺序", 0), Ascending("曲序正排", 3), Descending("曲序倒排", 4),
    Title("按歌名", 1), Artist("按歌手", 2);

    /** Source numbers are assigned once, before sorting, filtering or discarding locked entries. */
    fun arrange(source: List<Track>): List<IndexedValue<Track>> {
        val rows = source.withIndex().toList()
        return when (this) {
            Original, Ascending -> rows
            Descending -> rows.asReversed()
            Title -> rows.sortedBy { it.value.title }
            Artist -> rows.sortedBy { it.value.artist }
        }
    }
}

/** A verified "My favorites" list has a single order even when opened from the account
 * directory. Neither a public playlist with that number nor an unbound candidate qualifies.
 */
internal fun songOrderKey(owner: String, shelf: String, favoriteId: String?): String {
    // Keep the legacy device setting for guests only. Media access itself remains device-wide.
    if (shelf == "local" && owner != "guest") return "order:$owner:local"
    val favorite = !favoriteId.isNullOrBlank() && shelf == "${owner}:sheet:USER:$favoriteId"
    return if (favorite) "order:$owner:hearts" else "order:$shelf"
}

/** Retain the current choice when storage fails. Serialize commits so an older write can
 * never overtake a new one, even after leaving this page. Only the latest attempt reports.
 */
internal class SongOrdering(
    private val scope: CoroutineScope,
    read: () -> Int,
    private val write: suspend (Int) -> Boolean
) {
    private val pending = Mutex()
    private var revision = 0L
    var problem by mutableStateOf<String?>(null)
        private set
    var value by mutableStateOf(try {
        val stored = read()
        SongOrder.entries.first { it.code == stored }
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        problem = "无法读取排序，已使用原始顺序"
        SongOrder.Original
    })
        private set

    fun choose(next: SongOrder) {
        if (next == value && problem == null) return
        value = next
        problem = null
        val attempt = ++revision
        scope.launch {
            pending.withLock {
                if (attempt != revision) return@withLock
                val saved = try {
                    write(next.code)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!saved && attempt == revision) problem = "排序仅在本次生效，未能保存"
            }
        }
    }
}

/** Search all human-readable credits, including featured artists missing from the display
 * field. Do not use IDs, cloud file names, URIs or other private fields as search aliases.
 */
internal class CreditQuery(input: String) {
    private val key = input.trim()
    private val combined = ' ' in key
    // These characters have no case variants. For other scripts, including mixed queries,
    // preserve the existing Unicode ignore-case semantics rather than lowercasing all credits.
    private val ignoreCase = key.any { it !in '\u4e00'..'\u9fff' && it !in '0'..'9' && it != ' ' }

    fun matches(track: Track) = matches(track.title, track.artist, track.album, track.artists)

    fun matches(title: String, artist: String, album: String, artists: List<SongArtist>): Boolean {
        if (key.isEmpty() || contains(title) || contains(artist) || contains(album) ||
            artists.any { contains(it.name) }) return true
        if (!combined) return false
        val labels = buildList {
            add(title)
            if (artist.isNotBlank()) add(artist)
            for (person in artists) if (person.name.isNotBlank() && person.name != artist) add(person.name)
            if (album.isNotBlank()) add(album)
        }
        return contains(labels.joinToString(" "))
    }

    private fun contains(label: String) = label.contains(key, ignoreCase)
}

internal fun Track.matches(input: String) = CreditQuery(input).matches(this)

/** Match the exact occurrence before falling back to a recording on another shelf.
 * Only one visible row can be highlighted, even in a damaged list with duplicate IDs.
 */
internal fun List<Track>.currentOccurrence(current: Track?): Int {
    if (current == null || current.unavailable) return -1
    val reference = indexOfFirst { it === current }
    if (reference >= 0) return reference
    val exact = indexOfFirst { it.id == current.id }
    if (exact >= 0) return exact
    val recording = current.recordingId
    return indexOfFirst { it.recordingId == recording }
}
