package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.Track
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only these complete online views publish directly. Account lists always go through
 * PlaylistSync's confirmed directory and read-back, even if their IDs look public.
 */
internal fun Kind.canSaveSnapshot(archived: Boolean) = !archived && when (this) {
    Kind.PLAYLIST, Kind.RANK, Kind.ARTIST, Kind.ALBUM, Kind.DAILY -> true
    else -> false
}

internal val Results.hasRowsOrKnownEmpty get() = count > 0 || fromSnapshot || emptyPlaylistId != null

/** Capture the Room header before starting the request. A successful read of a missing
 * header is a valid version. An unreadable header returns no authority to write.
 *
 * Two overlapping refreshes can both observe an absent header, even when another window
 * published and then removed a copy in between. A failed write can be retried after its
 * loading job ends, so the version itself keeps the shared marker alive for that shelf.
 */
internal class SnapshotVersion private constructor(private val shelf: String, private val marker: Marker) {
    private class Marker(@Volatile var replaced: Boolean = false)
    private var added: Long? = null
    var published = false
        private set

    fun matches(latest: Long?) = !marker.replaced && latest == added

    fun matchesPlaylist(id: String) = publicPlaylistId(id) &&
        shelf.snapshotKindFor(shelf.substringBefore(':')) == Kind.PLAYLIST && shelf.substringAfterLast(':') == id

    /** Called inside the publication gate after the Room transaction has committed. */
    fun committed() {
        published = true
        synchronized(readers) {
            marker.replaced = true
            if (readers[shelf]?.get() === marker) readers.remove(shelf)
        }
    }

    companion object {
        private val readers = mutableMapOf<String, WeakReference<Marker>>()

        suspend fun capture(
            shelf: String, report: (Exception) -> Unit, revision: suspend () -> Long?
        ): SnapshotVersion? {
            val marker = synchronized(readers) {
                readers.entries.removeAll { it.value.get() == null }
                readers[shelf]?.get() ?: Marker().also { readers[shelf] = WeakReference(it) }
            }
            return try {
                val version = SnapshotVersion(shelf, marker)
                version.added = revision()
                currentCoroutineContext().ensureActive()
                version
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                report(e)
                null
            }
        }
    }
}

/** One instance per CatalogPage. A failed write retains its exact rows and the previous
 * Room revision, never an API call, account credential or a deferred edit.
 */
internal class SnapshotRecovery(private val report: (String, Exception) -> Unit) {
    private class Pending(val tracks: List<Track>, val emptyPlaylistId: String?, val version: SnapshotVersion)
    private var pending by mutableStateOf<Pending?>(null)
    var message by mutableStateOf<String?>(null)
        private set
    private var writer by mutableStateOf<Any?>(null)
    val saving get() = writer != null

    fun canRetry(data: Results) = pending?.tracks === data.tracks &&
        pending?.emptyPlaylistId == data.emptyPlaylistId && !data.more && !data.fromSnapshot &&
        (data.emptyPlaylistId == null || data.error == null)

    /** A subsequent refresh can contradict the zero count before all pages arrive.
     * An incomplete request must never leave the old empty result authorized to delete rows.
     */
    fun beginPublicRefresh() {
        if (pending?.emptyPlaylistId != null) clear()
    }

    /** An unreadable local copy must not prevent an online refresh. A real empty list
     * remains distinguishable from a failed read, especially for a pinned past day.
     */
    suspend fun <T> restore(read: suspend () -> T): T? {
        if (pending == null) message = null
        return try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            report("read", e)
            if (pending == null) message = "暂时无法读取本机快照。可联网刷新列表。"
            null
        }
    }

    fun clear() {
        pending = null
        message = null
    }

    /** Compare the pre-request version again under the same gate as cleanup and publication.
     * A retry uses the failed attempt's version. A cached daily result is published only once.
     */
    suspend fun save(
        data: Results, retry: Boolean, valid: () -> Boolean, revision: suspend () -> Long?,
        initial: SnapshotVersion? = null,
        write: suspend (List<Track>) -> Unit
    ): Boolean {
        if (!valid() || data.loading || retry && (saving || !canRetry(data))) return false
        if (!retry) clear()
        if (data.fromSnapshot || data.cards.isNotEmpty() || data.more ||
            data.count != data.total || data.received != data.count || !retry && data.error != null) return false
        val emptyId = data.emptyPlaylistId
        if (data.tracks.isEmpty()) {
            if (emptyId == null || data.page != 1 || data.estimated) return false
        } else if (emptyId != null) return false
        if (data.tracks.any { it.unavailable }) {
            message = "列表含受限条目，本次未保存离线快照。"
            return false
        }
        val expected = if (retry) pending?.version else initial
        if (expected == null) {
            message = "刷新前无法核对本机快照，本次未保存。请稍后刷新列表。"
            return false
        }
        if (expected.published || emptyId != null && !expected.matchesPlaylist(emptyId)) return false
        val token = Any()
        writer = token
        try {
            return PlaylistSync.withSnapshotLock {
                if (!valid() || expected.published) return@withSnapshotLock false
                val before = try {
                    revision()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (valid()) {
                        report("revision", e)
                        message = if (retry) "暂时无法核对本机快照，请稍后重试。"
                            else "无法核对本机快照，本次未保存。请稍后刷新列表。"
                    }
                    return@withSnapshotLock false
                }
                if (!valid()) return@withSnapshotLock false
                if (!expected.matches(before)) {
                    pending = null
                    message = "本机快照已更新或移除。请刷新列表后再保存。"
                    return@withSnapshotLock false
                }
                try {
                    write(data.tracks)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (valid()) {
                        report("save", e)
                        pending = Pending(data.tracks, emptyId, expected)
                        message = "本次列表未能保存到本机。请检查可用空间后重试。"
                    }
                    return@withSnapshotLock false
                }
                expected.committed()
                currentCoroutineContext().ensureActive()
                if (!valid()) return@withSnapshotLock false
                clear()
                true
            }
        } finally {
            if (writer === token) writer = null
        }
    }
}

@Composable
internal fun SnapshotNotice(state: SnapshotRecovery, data: Results, retry: () -> Unit) {
    val message = state.message ?: return
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.canRetry(data)) {
            TextButton(retry, enabled = !state.saving && !data.loading) {
                Text(if (state.saving) "正在保存" else "重试保存")
            }
        }
    }
}
