package cn.flc.bk

import android.content.Context
import android.util.Log
import android.util.LruCache
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackScope
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

internal fun PlaybackState.activeArtwork(): List<CoverSource> =
    listOfNotNull(current, pending, failed, upcoming.firstOrNull())
        .mapNotNull { it.remoteCover() }.distinct()

internal enum class ArtworkWriteProblem { SPACE, STORAGE }
internal data class ArtworkUsage(
    val all: List<ArtworkEntry>,
    val removable: List<ArtworkEntry>,
    val lastWriteProblem: ArtworkWriteProblem?,
    val restoring: Boolean = false,
    val trimFailed: Boolean = false
)

/** A not-yet-restored player and a confirmed empty queue cannot share cleanup permissions.
 * Capture the exact playback scope so even a new login for the same owner invalidates a pass.
 */
internal data class ArtworkProtection(val scope: PlaybackScope, val sources: List<CoverSource>) {
    fun retained(leases: ArtworkLeases) =
        leases.protectedKeys() + sources.mapNotNull { artworkKey(scope.owner, it) }
}

internal fun PlaybackScope?.artworkProtection(
    owner: String, login: Any?, read: () -> PlaybackState
): ArtworkProtection? = if (this != null && matches(owner, login)) ArtworkProtection(this, read().activeArtwork()) else null

internal fun ArtworkProtection?.removable(rows: List<ArtworkEntry>, leases: ArtworkLeases): List<ArtworkEntry> =
    if (this == null) emptyList() else removableArt(rows, retained(leases), 0)

/** Only the original network reader can display a response without checking reuse permission. */
internal class ArtworkRead(val record: StoredArtwork, val reused: Boolean)

/** Accessed only from the file dispatcher. Multiple surfaces can hold the same thumbnail. */
internal class ArtworkLeases(private val protectionChanged: (ArtworkKey) -> Unit = {}) {
    private class Entry(val writer: Mutex = Mutex(), var count: Int = 0)
    private val users = mutableMapOf<ArtworkKey, Entry>()

    /** Serialize only duplicate images. Unrelated visible rows must be free to join the same
     * metadata batch even if their key hashes collide. Last release retires the mutex too.
     */
    fun acquire(key: ArtworkKey): Mutex {
        val entry = users.getOrPut(key) { Entry() }
        if (++entry.count == 1) protectionChanged(key)
        return entry.writer
    }
    fun release(key: ArtworkKey): Boolean {
        val entry = checkNotNull(users[key])
        if (--entry.count == 0) {
            users.remove(key)
            protectionChanged(key)
            return true
        }
        return false
    }
    fun protectedKeys() = users.keys.toSet()
}

/** Application-private, owner-scoped online cover cache. A small compressed LRU shares a single
 * immutable image among the capsule, player, theme, visible list, notification and widget.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal object ArtworkCache {
    private val files = Dispatchers.IO.limitedParallelism(1)
    private val requests = Semaphore(3)
    val revision = MutableStateFlow(0)
    // The settings screen scans the directory on revision changes. A second reader for the
    // same image does not change which files can be removed.
    private val leases = ArtworkLeases { key -> if (key.persistent) revision.update { it + 1 } }
    private var storage: ArtworkStorage? = null
    private var observer: Job? = null
    private val watchProtection = MutableStateFlow(false)
    private val protectionChanged = MutableStateFlow(0)
    private class Retry(val state: ArtworkStorage, val delayMs: Long)
    private val delayed = MutableStateFlow<Retry?>(null)
    private val recovered = mutableSetOf<String>()
    private val writeProblems = mutableMapOf<String, ArtworkWriteProblem>()
    private val memory = object : LruCache<ArtworkKey, StoredArtwork>(4 * 1024 * 1024) {
        override fun sizeOf(key: ArtworkKey, value: StoredArtwork) = value.data.size + 256
    }

    /** All calls run on files. No active staging file can overlap the one-time recovery scan. */
    private fun store(context: Context, session: ActiveScope): ArtworkStore {
        val disk = ArtworkStore(File(checkNotNull(context.cacheDir), "bk-covers-v1"))
        if (session.isCurrentSession() && session.owner !in recovered) {
            val complete = optional("recover") { disk.recover(session.owner) { session.isCurrentSession() } }
            if (complete != null && session.isCurrentSession()) recovered.add(session.owner)
        }
        return disk
    }

    private fun protection(session: ActiveScope): ArtworkProtection? {
        if (!session.isCurrentSession()) return null
        return Playback.restoredScope.value.artworkProtection(session.owner, session.login) { Playback.state.value }
    }

    private inline fun <T> optional(action: String, onFailure: (Exception) -> Unit = {}, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        // The message of an IO exception may contain a signed URL or file location.
        Log.w("Artwork", "$action: ${e.javaClass.simpleName}")
        onFailure(e)
        null
    }

    private suspend fun read(context: Context, session: ActiveScope, key: ArtworkKey): StoredArtwork? = withContext(files) {
        val now = System.currentTimeMillis()
        memory.get(key)?.let { record ->
            if (record.expires > now) return@withContext record
            if (!record.reusable(now, offline = true)) memory.remove(key)
            return@withContext record.takeIf { it.reusable(now, offline = true) && context.definitelyOffline() }
        }
        val disk = optional("read") { store(context, session).get(key, now) { context.definitelyOffline() } }
            ?: return@withContext null
        memory.put(key, disk)
        disk
    }

    private fun storageFor(context: Context, session: ActiveScope): ArtworkStorage? {
        if (!session.isCurrentSession()) return null
        return storage?.takeIf { it.owner == session.owner }
            ?: ArtworkStorage(session.owner, context.noBackupFilesDir).also { storage = it }
    }

    suspend fun policy(context: Context, session: ActiveScope): ArtworkStoragePolicy = withContext(files) {
        storageFor(context, session)?.policy ?: throw CancellationException("Account changed")
    }

    /** Compare and persist on the same serial dispatcher as the final image rename. A rejected
     * edit cannot change the generation, delete files or affect another window's choice.
     */
    suspend fun setPolicy(
        context: Context, session: ActiveScope, expected: ArtworkStoragePolicy, next: ArtworkStoragePolicy
    ): Boolean = withContext(files) {
        if (!session.isCurrentSession()) return@withContext false
        val state = optional("policy") { storageFor(context, session) } ?: return@withContext false
        if (optional("commit") { state.update(expected, next) { isActive && session.isCurrentSession() } } != true) {
            return@withContext false
        }
        if (expected != next) {
            revision.update { it + 1 }
            if (expected.limitMiB != next.limitMiB || expected.damaged) trim(context, session, state)
        }
        true
    }

    /** One application observer. Only a pending pass needs playback changes. Progress ticks and
     * unrelated lease churn must not cause directory scans. The first pass also covers a restart
     * between saving a smaller limit and finishing the cleanup.
     */
    @Synchronized
    fun observe(context: Context, scope: CoroutineScope) {
        if (observer?.isActive == true) return
        val application = context.applicationContext
        observer = scope.launch(files) {
            launch {
                delayed.collectLatest { attempt ->
                    if (attempt == null) return@collectLatest
                    delay(attempt.delayMs)
                    val current = Catalog.active.value ?: return@collectLatest
                    if (delayed.value === attempt && storage === attempt.state && current.owner == attempt.state.owner) {
                        trim(application, current, attempt.state)
                    }
                }
            }
            var previous: ActiveScope? = null
            var restored: PlaybackScope? = null
            val playing = watchProtection.flatMapLatest { waiting ->
                if (waiting) Playback.state.map { it.activeArtwork() }.distinctUntilChanged()
                else flowOf(emptyList<CoverSource>())
            }
            combine(Catalog.active, Playback.restoredScope, playing, protectionChanged) { session, ready, _, _ ->
                session to ready
            }.collect { (session, ready) ->
                if (session !== Catalog.active.value || ready !== Playback.restoredScope.value) return@collect
                val initial = session !== previous || restored !== ready
                previous = session
                restored = ready
                if (initial) {
                    watchProtection.value = false
                    delayed.value = null
                    revision.update { it + 1 }
                }
                if (session == null) return@collect
                val snapshot = protection(session) ?: return@collect
                val state = optional("policy") { storageFor(application, session) } ?: return@collect
                if (!initial && (!state.pending || !state.released(snapshot.retained(leases)))) return@collect
                trim(application, session, state, restart = initial)
            }
        }
    }

    /** Retry only automatic quota enforcement. Manual cleanup never expands or replays a
     * previously confirmed selection after identities or protection have changed.
     */
    suspend fun retryTrim(context: Context, session: ActiveScope) = withContext(files) {
        val state = storage?.takeIf { it.owner == session.owner && it.trimFailed } ?: return@withContext
        trim(context, session, state, restart = true)
    }

    private fun CoroutineScope.trim(
        context: Context, session: ActiveScope, state: ArtworkStorage, restart: Boolean = false
    ) {
        if (state.policy.damaged) return
        val snapshot = protection(session) ?: return
        val wasFailed = state.trimFailed
        if (restart) state.beginRetry()
        var changed = false
        val disk = optional("store") { store(context, session) }
        if (disk == null) state.trimFailure() else optional("trim") {
            state.trim(disk, snapshot.retained(leases), valid = {
                isActive && snapshot == protection(session)
            }) {
                memory.remove(it)
                changed = true
            }
        }
        watchProtection.value = state.pending && !state.trimFailed
        delayed.value = state.retryDelayMs?.let { Retry(state, it) }
        if (changed || wasFailed != state.trimFailed) revision.update { it + 1 }
        if (state.interrupted && session.isCurrentSession()) protectionChanged.update { it + 1 }
    }

    private suspend fun save(
        context: Context, session: ActiveScope, key: ArtworkKey, value: StoredArtwork, permit: Any?
    ) =
        withContext(files) {
            if (!key.persistent || !session.isCurrentSession()) return@withContext
            val owner = storage?.takeIf { it.owner == key.owner }
            val state = when (value.disposition(System.currentTimeMillis(), owner, permit)) {
                ArtworkDisposition.MEMORY_ONLY -> {
                    memory.put(key, value)
                    return@withContext
                }
                ArtworkDisposition.INVALIDATE -> {
                    memory.remove(key)
                    if (optional("invalidate") { store(context, session).invalidate(key) } == true) {
                        owner?.estimatedBytes = null
                        revision.update { it + 1 }
                    }
                    return@withContext
                }
                ArtworkDisposition.STORE -> checkNotNull(owner)
            }
            memory.put(key, value)
            optional<Unit>("store", onFailure = { error ->
                if (isActive && session.isCurrentSession()) {
                    val reason = if (error is ArtworkSpaceUnavailable) ArtworkWriteProblem.SPACE else ArtworkWriteProblem.STORAGE
                    if (writeProblems.put(key.owner, reason) != reason) revision.update { it + 1 }
                }
            }) {
                val disk = store(context, session)
                val saved = disk.put(key, value, System.currentTimeMillis()) {
                    isActive && session.isCurrentSession() && state.accepts(permit)
                }
                if (saved) {
                    writeProblems.remove(key.owner)
                    revision.update { it + 1 }
                    if (state.added(key, value.sizeOnDisk)) trim(context, session, state)
                }
            }
        }

    /** A lease spans both the network request and the lifetime of the visible result. Each
     * caller checks the original login again after any suspension, including a same-user relogin.
     */
    suspend fun display(
        context: Context, session: ActiveScope, song: Track, background: Boolean,
        show: suspend (ByteArray) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (!session.isCurrentSession() || song.uri != null ||
            song.isCloud && !song.id.startsWith("cloud:${session.owner}:")) return@withContext
        val source = song.remoteCover() ?: return@withContext
        val key = artworkKey(session.owner, source) ?: return@withContext
        val cacheable = key.persistent && !song.isCloud
        var held = false
        try {
            var hit: ArtworkRead? = null
            var permit: Any? = null
            val writer = withContext(files) {
                if (cacheable) permit = optional("policy") { storageFor(context, session)?.permit }
                val shared = leases.acquire(key)
                held = true
                // Returning to a recently visible row needs neither a new worker nor a
                // second trip to the file dispatcher. Stale records still take the full path.
                if (cacheable && !shared.isLocked) {
                    val record = memory.get(key)
                    if (record != null && record.expires > System.currentTimeMillis()) {
                        hit = ArtworkRead(record, reused = true)
                    }
                }
                shared
            }
            suspend fun load(): ArtworkRead? = writer.withLock {
                // This may run in the session's scope after the first visible caller leaves.
                currentCoroutineContext().ensureActive()
                if (!session.isCurrentSession()) return@withLock null
                if (cacheable) read(context, session, key)?.let { return@withLock ArtworkRead(it, reused = true) }
                // Collect visible rows before taking an image slot. Taking it earlier would
                // break a single screenful into many requests of three titles each.
                val url = when (source) {
                    is CoverSource.Address -> source.url
                    is CoverSource.Recording -> optional("catalogue") {
                        if (context.artworkBudget(background) == null) null else session.covers.resolve(source.song)
                    } ?: return@withLock null
                }
                val incoming = requests.withPermit {
                    if (!session.isCurrentSession()) return@withPermit null
                    optional("load") { context.fetchArtwork(url, background) }
                } ?: return@withLock null
                currentCoroutineContext().ensureActive()
                if (!session.isCurrentSession()) return@withLock null
                if (cacheable) save(context, session, key, incoming, permit)
                ArtworkRead(incoming, reused = false)
            }
            val result = hit ?: if (cacheable) session.covers.picture(key, background, ::load) else load()
            if (result == null) return@withContext
            ensureActive()
            val record = result.record
            if (result.reused) {
                val now = System.currentTimeMillis()
                if (record.expires <= now && !record.reusable(now, context.definitelyOffline())) return@withContext
            }
            if (session.isCurrentSession()) show(record.data)
        } finally {
            if (held) withContext(NonCancellable + files) {
                if (leases.release(key) && storage?.awaiting(key) == true) protectionChanged.update { it + 1 }
            }
        }
    }

    suspend fun usage(context: Context, session: ActiveScope): ArtworkUsage = withContext(files) {
        if (!session.isCurrentSession()) throw CancellationException("Account changed")
        val rows = store(context, session).list(session.owner)
        val state = storage?.takeIf { it.owner == session.owner }
        state?.estimatedBytes = rows.sumOf { it.size }
        val snapshot = protection(session)
        ArtworkUsage(rows, snapshot.removable(rows, leases), writeProblems[session.owner], restoring = snapshot == null,
            trimFailed = state?.trimFailed == true)
    }

    /** Remove only the exact owner and records confirmed by the user. Recheck live players
     * before each unlink and report a partial result on cancellation, session change or IO errors.
     */
    suspend fun clear(context: Context, session: ActiveScope, selected: List<ArtworkEntry>): Int = withContext(files) {
        val snapshot = protection(session) ?: return@withContext 0
        val disk = store(context, session)
        val keep = snapshot.retained(leases)
        var removed = 0
        try {
            for (row in selected) {
                ensureActive()
                if (snapshot != protection(session)) break
                if (row.key in keep) continue
                if (optional("remove") { disk.remove(session.owner, row) } == true) {
                    memory.remove(row.key)
                    removed++
                }
            }
            removed
        } finally {
            storage?.takeIf { it.owner == session.owner }?.estimatedBytes = null
            revision.update { it + 1 }
        }
    }
}
