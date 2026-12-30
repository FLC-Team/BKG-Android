package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** A private file must never be resolved through the public recording catalogue. */
internal fun Track.canOpenCatalogue() =
    uri == null && id.startsWith("kg:") && (safeId(audioId) || libraryHash != null)

internal val Track.vipBadge get() = uri == null && id.startsWith("kg:") &&
    (vip || privilege == 8 || privilege == 10)

private val privateMetadata = Regex(
    """(?i)(?:://|\\|[a-z]:/|(?:^|[^\p{L}\p{N}])/|/(?:storage|sdcard|data|mnt)/|(?:token|password|cookie|authorization)\s*[:=])"""
)

/** Providers can fill a title with an absolute path. Never copy that field to another app. */
internal fun String.publicMediaLabel(): String? = takeIf { label ->
    label.length <= 512 && label.isNotBlank() && label.none { it.isISOControl() } &&
        !privateMetadata.containsMatchIn(label)
}

/** Both comments and related recordings use album_audio_id. A missing ID may be recovered
 * only through the exact hash. The same audio can appear under different IDs on different
 * releases. A known album disagreement must not redirect comments to another release.
 */
internal suspend fun Track.catalogueAudioId(resolveByHash: suspend (String) -> Track): String {
    check(canOpenCatalogue()) { "此曲目没有公开曲库信息" }
    if (safeId(audioId)) return audioId
    val expected = checkNotNull(libraryHash)
    val result = resolveByHash(expected)
    check(matchesCatalogueDetail(result, expected)) { "无法确认对应的曲库版本" }
    return result.audioId
}

internal fun Track.matchesCatalogueDetail(result: Track, expectedHash: String): Boolean =
    (!safeId(albumId) || !safeId(result.albumId) || albumId == result.albumId) &&
        result.libraryHash == expectedHash && safeId(result.audioId)

/** Track raw page progress separately from visible rows. The service may include the source song,
 * or overlap two pages. A duplicate recording never takes the place of a new issue of the album.
 */
internal data class VersionWindow(
    val items: List<Track> = emptyList(),
    val page: Int = 0,
    val received: Int = 0,
    val more: Boolean = true,
    val estimated: Boolean = false,
    val total: Int = 0
) {
    fun append(source: Track, id: String, batch: Results): VersionWindow {
        check(batch.page == page + 1 && batch.total >= 0 && batch.cards.isEmpty()) { "版本分页无效，请刷新" }
        check(batch.tracks.all { it.canOpenCatalogue() }) { "部分版本缺少有效的曲库标识" }
        if (batch.tracks.isEmpty()) {
            check((page == 0 && batch.total == 0 || page > 0 && estimated && batch.total <= received)) {
                "没有收到完整的版本列表，请重试"
            }
            return copy(page = batch.page, more = false)
        }
        val count = Math.addExact(received, batch.tracks.size)
        // A full page without a total carries a one-row probe, not a new authoritative count.
        val keepTotal = page > 0 && !estimated && batch.estimated
        val nextTotal = if (keepTotal) total else batch.total
        check(page == 0 || estimated || nextTotal >= total) { "版本列表已变化，请刷新" }
        val keys = items.mapTo(mutableSetOf()) { it.recordingId }
        val fresh = batch.tracks.filter { row ->
            row.audioId != id && row.recordingId != source.recordingId && keys.add(row.recordingId)
        }
        check(page == 0 || fresh.isNotEmpty()) { "没有发现新的版本，请刷新后重试" }
        return VersionWindow(items + fresh, batch.page, count, count < nextTotal,
            batch.estimated && !keepTotal, nextTotal)
    }
}

/** All requests belong to one dialog on one account. Rotation keeps both the page and its
 * scroll position. Dismissal invalidates pending resolutions as well as pending page requests.
 */
internal class SongVersions(
    private val scope: CoroutineScope,
    private val resolve: suspend (String) -> Track,
    private val query: suspend (String, Int) -> Results
) {
    var source by mutableStateOf<Track?>(null)
        private set
    var result by mutableStateOf(VersionWindow())
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var id: String? = null
    private var pending: Job? = null
    private var generation = 0L
    private var retryAppend by mutableStateOf(false)
    val showRefreshStatus get() = !retryAppend && result.items.isNotEmpty() && (loading || error != null)

    fun open(song: Track) {
        if (!song.canOpenCatalogue()) return
        close()
        source = song
        load()
    }

    fun retry() = load(retryAppend)

    fun load(append: Boolean = false) {
        val song = source ?: return
        if (loading || append && (!result.more || result.page == 0)) return
        val request = ++generation
        val base = if (append) result else VersionWindow()
        retryAppend = append
        loading = true
        error = null
        pending = scope.launch {
            try {
                val audioId = id ?: song.catalogueAudioId(resolve)
                ensureActive()
                if (generation != request) return@launch
                id = audioId
                val batch = query(audioId, base.page + 1)
                ensureActive()
                if (generation == request) result = base.append(song, audioId, batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == request) error =
                    (e as? IllegalStateException)?.message?.takeIf {
                        it.isNotBlank() && it.length <= 96 && commentText(it) == it
                    } ?: "其他版本暂时无法读取"
            } finally {
                if (generation == request) loading = false
            }
        }
    }

    fun close() {
        generation++
        pending?.cancel()
        pending = null
        result = VersionWindow()
        source = null
        id = null
        error = null
        loading = false
    }
}
