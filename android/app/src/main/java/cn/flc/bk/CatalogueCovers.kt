package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A public URL is already an address. A missing cover is identified only by a verified
 * recording, never by a title, a search term or a private cloud or local file.
 */
internal sealed interface CoverSource {
    data class Address(val url: String) : CoverSource
    data class Recording(val song: Track) : CoverSource
}

internal fun Track.remoteCover(): CoverSource? = when {
    uri != null || unavailable -> null
    artwork.isNotBlank() -> CoverSource.Address(artwork)
    else -> catalogueRequest()?.let(CoverSource::Recording)
}

/** Group only live, visible requests. No catalogue-wide scan, disk index or per-row retry loop.
 * A batch survives any single caller leaving, but is cancelled when its last caller leaves.
 */
internal class CatalogueCovers(
    private val current: () -> Boolean,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val collect: suspend () -> Unit = { delay(80) },
    private val fetch: suspend (List<Track>) -> List<String>
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val network = Mutex()
    private val lock = Any()
    private var generation = 0L
    private var collecting: Batch? = null
    private val active = mutableMapOf<Track, Batch>()
    private data class Cached(val time: Long, val url: String?)
    private val recent = LinkedHashMap<Track, Cached>(64, .75f, true)
    private data class Request(val key: ArtworkKey, val background: Boolean, val generation: Long)
    private class Picture(val request: Request, val task: Deferred<ArtworkRead?>) {
        var readers = 0
    }
    private val pictures = mutableMapOf<Request, Picture>()

    /** Share only an in-flight public load, scoped to this login and network budget. A transient
     * response is reserved for its original reader. Each other reader must make an independent
     * request if HTTP freshness does not permit reuse. A failed load has no automatic retry.
     */
    suspend fun picture(key: ArtworkKey, background: Boolean, load: suspend () -> ArtworkRead?): ArtworkRead? {
        currentCoroutineContext().ensureActive()
        if (!key.persistent) return null
        var original = false
        val picture = synchronized(lock) {
            if (!scope.isActive || !current()) return null
            val request = Request(key, background, generation)
            val group = pictures[request]?.takeUnless { it.task.isCompleted } ?: run {
                original = true
                Picture(request, scope.async(start = CoroutineStart.LAZY) { load() }).also { pictures[request] = it }
            }
            group.readers++
            group
        }
        val result = try {
            picture.task.await() ?: return null
        } finally {
            synchronized(lock) {
                if (--picture.readers == 0) {
                    pictures.remove(picture.request, picture)
                    picture.task.cancel()
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (!current() || !scope.isActive) return null
        if (original || result.reused) return result
        if (result.record.expires > System.currentTimeMillis()) return ArtworkRead(result.record, reused = true)
        return load()
    }

    private inner class Batch {
        val started = generation
        val readers = linkedMapOf<Track, Int>()
        val task = scope.async<Map<Track, String>>(start = CoroutineStart.LAZY) {
            collect()
            network.withLock {
                val rows = synchronized(lock) {
                    if (collecting === this@Batch) collecting = null
                    readers.keys.toList()
                }
                ensureActive()
                if (rows.isEmpty() || !current()) return@withLock emptyMap()
                val result = fetch(rows)
                ensureActive()
                check(result.size == rows.size) { "Incomplete catalogue cover batch" }
                synchronized(lock) {
                    if (!scope.isActive || !current()) return@withLock emptyMap()
                    val found = mutableMapOf<Track, String>()
                    rows.forEachIndexed { index, song ->
                        if (active[song] !== this@Batch) return@forEachIndexed
                        val url = result[index].takeIf { it.startsWith("https://") && stableCover(it) == it }
                        if (url != null) found[song] = url
                        if (url != null || started == generation) recent[song] = Cached(now(), url)
                        if (recent.size > 192) recent.remove(recent.keys.first())
                    }
                    found
                }
            }
        }
    }

    /** Only identity fields are sent. Keep short-lived positive and negative answers in this
     * login's memory. The image cache separately enforces the CDN's actual response headers.
     */
    suspend fun resolve(track: Track): String? {
        val song = track.catalogueRequest() ?: return null
        currentCoroutineContext().ensureActive()
        val batch = synchronized(lock) {
            if (!scope.isActive || !current()) return null
            val cached = recent[song]
            if (cached != null && now() - cached.time in 0L until 60_000L) return cached.url
            val group = active[song]?.takeIf { it.started == generation } ?: collecting ?: Batch().also { collecting = it }
            active[song] = group
            group.readers[song] = (group.readers[song] ?: 0) + 1
            if (group.readers.size == 50 && collecting === group) collecting = null
            group
        }
        try {
            val found = batch.task.await()[song]
            return found.takeIf { current() && scope.isActive }
        } finally {
            synchronized(lock) {
                val left = batch.readers.getValue(song) - 1
                if (left == 0) {
                    batch.readers.remove(song)
                    active.remove(song, batch)
                } else batch.readers[song] = left
                if (batch.readers.isEmpty()) {
                    if (collecting === batch) collecting = null
                    batch.task.cancel()
                }
            }
        }
    }

    /** An optional lookup may have lost connectivity after part of its batch succeeded.
     * Retry misses once on the new network without allowing late old misses to mask the retry.
     */
    fun reconnected() = synchronized(lock) {
        generation++
        collecting = null
        recent.values.removeAll { it.url == null }
    }

    /** Close even on a same-account re-login. Late metadata must not reach a new session. */
    override fun close() {
        scope.cancel()
        synchronized(lock) { recent.clear() }
    }
}
