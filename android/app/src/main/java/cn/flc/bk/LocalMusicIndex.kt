package cn.flc.bk

import android.content.Context
import android.util.Log
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock

/** File IDs from account playlists are occurrence IDs. Only an ordinary canonical recording
 * carrying its own 32-character file hash can be compared with a local library entry.
 */
internal fun Track.localMatchHash(): String? {
    val key = libraryHash ?: return null
    if (key.all { it == '0' } || catalogueRequest() == null) return null
    if (id != recordingId && (!safeId(fileId) || id != "$recordingId:entry:$fileId")) return null
    return key
}

private fun List<LocalIndexEntry>.sameContent(): Boolean {
    val first = firstOrNull() ?: return false
    return all { it.digest == first.digest && it.bytes == first.bytes }
}

/** Only the recording hash and unambiguous file size reach the UI. No path or digest. */
internal class LocalCandidates(rows: List<LocalIndexEntry>) {
    val files = rows.size
    private val matches = rows.groupBy { it.hash }.filterValues { it.sameContent() }.mapValues { it.value.first().bytes }
    val recordings get() = matches.size

    fun fileSize(track: Track): Long? = matches[track.localMatchHash()]?.takeIf { it > 0 }

    operator fun contains(track: Track) =
        matches.isNotEmpty() && track.localMatchHash()?.let { it in matches } == true
}

/** Re-read both the file and the database link. A renamed, revoked or replaced file cannot
 * silently play under the original recording, even if a provider recycles a document ID.
 */
internal suspend fun verifiedLocalTrack(
    owner: String, recording: Track,
    entries: suspend (String) -> List<LocalIndexEntry>,
    localTrack: suspend (String) -> Track?,
    fingerprint: suspend (Track) -> LocalFingerprint?,
    current: () -> Boolean
): Track? {
    val hash = recording.localMatchHash() ?: return null
    suspend fun checkScope() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Library session changed")
    }
    checkScope()
    val rows = entries(hash)
    checkScope()
    if (!rows.sameContent() || rows.any { it.owner != owner || it.hash != hash }) return null
    for (entry in rows) {
        checkScope()
        val local = localTrack(entry.localId) ?: continue
        if (!local.localReference() || local.id != entry.localId) continue
        if (local.durationMs > 0 && recording.durationMs > 0 &&
            kotlin.math.abs(local.durationMs - recording.durationMs) > 1_000L) continue
        checkScope()
        val value = fingerprint(local) ?: continue
        checkScope()
        if (value.hash != hash || value.digest != entry.digest || value.bytes != entry.bytes) continue
        val unchanged = localTrack(entry.localId) == local && entries(hash) == rows
        checkScope()
        if (!unchanged) return null
        return local
    }
    checkScope()
    return null
}

internal data class LocalIndexProgress(val done: Int, val total: Int)
internal data class LocalIndexResult(val indexed: Int, val skipped: Int)

/** One pass on explicit request. A cancelled or interrupted pass never replaces an existing index. */
internal suspend fun scanLocalIndex(
    owner: String, tracks: List<Track>, fingerprint: suspend (Track) -> LocalFingerprint?,
    progress: (LocalIndexProgress) -> Unit, current: () -> Boolean
): List<LocalIndexEntry> {
    val rows = ArrayList<LocalIndexEntry>()
    progress(LocalIndexProgress(0, tracks.size))
    for ((number, track) in tracks.withIndex()) {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Library session changed")
        if (track.localReference()) fingerprint(track)?.let { content ->
            rows.add(LocalIndexEntry(owner, track.id, content.hash, content.digest, content.bytes))
        }
        progress(LocalIndexProgress(number + 1, tracks.size))
    }
    currentCoroutineContext().ensureActive()
    if (!current()) throw CancellationException("Library session changed")
    return rows
}

internal class LocalMusicIndex(private val app: Context, private val session: ActiveScope) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val visible = MutableStateFlow<LocalCandidates?>(null)
    val candidates = visible.asStateFlow()
    private val owner get() = session.owner
    private val db get() = Catalog.db
    private fun current() = scope.isActive && session.isCurrentSession()
    private fun checkCurrent() {
        if (!current()) throw CancellationException("Library session changed")
    }

    /** Collect once per login, including playback with no Activity. No file is opened here. */
    fun start() {
        scope.launch {
            try {
                // Rebuilding identical rows after restoring permission must also clear decoder rejections.
                db.localIndex(owner).collect { rows ->
                    val next = LocalCandidates(rows)
                    withContext(Dispatchers.Main.immediate) {
                        checkCurrent()
                        val previousCount = visible.value?.files ?: 0
                        visible.value = next
                        if (previousCount > 0 || next.files > 0) Playback.localIndexChanged()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Library", "local index unavailable: " + error.javaClass.simpleName)
                visible.value = null
            }
        }
    }

    /** Compute on IO outside the library write lock. Revalidate the reviewed rows in the
     * short commit phase so an import or a file re-selection cannot publish stale associations.
     */
    suspend fun update(clear: Boolean, progress: (LocalIndexProgress) -> Unit): LocalIndexResult =
        withContext(Dispatchers.IO) {
            checkCurrent()
            val tracked = if (clear) emptyList() else db.localTracks()
            val rows = if (clear) emptyList() else scanLocalIndex(
                owner, tracked, { app.localFingerprint(it) }, progress, ::current
            )
            if (!clear && rows.isEmpty()) throw LocalSelectionError("没有可读取的本机音频，原有匹配已保留")
            audioLinkWrites.withLock {
                checkCurrent()
                if (!clear && db.localTracks() != tracked) {
                    throw LocalSelectionError("本地列表已变化，请重新建立匹配")
                }
                val task = currentCoroutineContext()
                task.ensureActive()
                db.replaceLocalIndex(owner, rows) { current() && task.isActive }
                // Retire a staged handoff before confirming a clear, even when the Room
                // collector has not yet observed the committed deletion.
                if (clear) withContext(Dispatchers.Main.immediate) {
                    checkCurrent()
                    if (visible.value?.files != 0) {
                        visible.value = LocalCandidates(emptyList())
                        Playback.localIndexChanged()
                    }
                }
            }
            LocalIndexResult(rows.size, tracked.size - rows.size)
        }

    suspend fun resolve(track: Track): Track? = withContext(Dispatchers.IO) {
        checkCurrent()
        try {
            verifiedLocalTrack(owner, track, { db.indexedLocal(owner, it) }, db::localTrack,
                { app.localFingerprint(it) }, ::current).also { checkCurrent() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            checkCurrent()
            Log.w("Library", "local playback lookup failed: " + error.javaClass.simpleName)
            null
        }
    }

    override fun close() {
        scope.cancel()
        visible.value = null
    }
}

/** Only a preloading hint. Neither this nor a visible badge is proof of read access. */
internal fun mayHaveLocalAudio(track: Track): Boolean {
    val active = Catalog.active.value ?: return false
    return active.isCurrentSession() && active.localAudio.candidates.value?.contains(track) == true
}

internal suspend fun matchedLocalAudio(track: Track): Track? {
    val active = Catalog.active.value ?: return null
    if (track.localMatchHash() == null) return null
    return active.localAudio.resolve(track)
}
