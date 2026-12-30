package cn.flc.bk.lyrics

import cn.flc.bk.player.Track
import cn.flc.bk.recordingId
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import uniffi.bk_core.ApiException

internal sealed interface LyricRead
/** A distinct event per source check. A previous document must stop driving both
 * surfaces before a provider that may have lost its grant is asked to open it again.
 */
internal class LyricChecking : LyricRead
internal class LyricUnavailable(val message: String, val instrumental: Boolean = false) : LyricRead
internal class LyricUpdate(val initial: LyricDocument, val refresh: suspend () -> LyricDocument?) : LyricRead

/** A confirmed instrumental is a recording-level result, never a synthetic timed line. */
private val LyricRead.reusable: Boolean
    get() = (this is LyricDocument && online) || (this is LyricUnavailable && instrumental)

/** Playlist occurrence IDs do not change a recording's lyrics. A replaced local permission
 * can point to another folder and therefore changes automatic same-name matching.
 */
internal fun Track.sharesLyricsWith(other: Track?) =
    other != null && recordingId == other.recordingId && uri == other.uri

/** Main-thread owner of one visible selection. Collectors share a single read, independently
 * of which surface opened first. No activity, preferences, progress or raw input is retained.
 */
internal class SharedLyricSource(
    private val scope: CoroutineScope,
    private val report: (Exception) -> Unit
) {
    private class Selection(owner: Any, val track: Track, val revision: Int) {
        val session = WeakReference(owner)
        val result = MutableStateFlow<LyricRead>(LyricChecking())
        var readers = 0
        var loading: Job? = null
        // The initial document can be displayed immediately. If the last reader leaves
        // before the refresh finishes, reopen the source instead of caching a cancelled job.
        var refreshPending = false
        val reusable get() = !refreshPending && result.value.reusable

        fun retire() {
            val task = loading
            loading = null
            task?.cancel()
        }
    }

    private var latest: Selection? = null

    fun current(result: LyricRead) = latest?.result?.value === result

    /** A menu edit can target the cached recording while another song plays with no
     * visible lyric surface. Invalidate that entry without disturbing any other reader.
     */
    fun forget(owner: Any, track: Track) {
        val entry = latest ?: return
        if (entry.session.get() !== owner || entry.track.recordingId != track.recordingId) return
        latest = null
        entry.retire()
    }

    /** Joining after a failure retries it. Recheck local files on every foreground entry,
     * including while the other surface is visible. Reuse verified online documents and
     * instrumental notices. Leave a blocked provider behind when no reader remains.
     */
    fun observe(
        owner: Any, track: Track, revision: Int, selected: () -> Boolean,
        read: suspend (previous: LyricDocument?) -> LyricRead
    ): Flow<LyricRead> = flow {
        if (!selected()) return@flow
        val entry = latest?.takeIf {
            it.session.get() === owner && it.track.sharesLyricsWith(track) && it.revision == revision
        } ?: Selection(owner, track, revision).also {
            latest?.retire()
            latest = it
        }
        entry.readers++
        try {
            val previous = entry.result.value as? LyricDocument
            if (entry.loading == null && !entry.reusable) {
                if (entry.result.value !is LyricChecking) entry.result.value = LyricChecking()
                entry.refreshPending = false
                val request = scope.launch(start = CoroutineStart.LAZY) {
                    val task = coroutineContext.job
                    try {
                        val result = try {
                            read(previous)
                        } catch (error: Exception) {
                            ensureActive()
                            if (!selected() || latest !== entry) return@launch
                            val instrumental = error.cause is ApiException.Instrumental
                            if (!instrumental && error !is CancellationException) report(error)
                            val reason = (error as? IllegalStateException)?.message?.takeIf {
                                it.length <= 160 && "://" !in it && it.any { char -> char in '\u4e00'..'\u9fff' }
                            }
                            LyricUnavailable(reason ?: "歌词暂时无法读取", instrumental)
                        }
                        ensureActive()
                        if (latest !== entry || entry.loading !== task || !selected()) return@launch
                        if (result !is LyricUpdate) entry.result.value = result
                        else {
                            entry.refreshPending = true
                            entry.result.value = result.initial
                            // Network or storage failure never replaces a valid displayed version.
                            val updated = try {
                                result.refresh()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (problem: Exception) {
                                if (problem.cause !is ApiException.Instrumental) report(problem)
                                null
                            }
                            ensureActive()
                            if (latest !== entry || entry.loading !== task || !selected()) return@launch
                            entry.refreshPending = false
                            if (updated != null) entry.result.value = updated
                        }
                    } finally {
                        if (entry.loading === task) entry.loading = null
                    }
                }
                entry.loading = request
                request.start()
            }
            emitAll(entry.result)
        } finally {
            entry.readers--
            if (entry.readers == 0) {
                entry.retire()
                if (latest === entry && !entry.reusable) latest = null
            }
        }
    }
}
