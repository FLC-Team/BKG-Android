package cn.flc.bk.lyrics

import android.content.Context
import android.util.Log
import cn.flc.bk.Account
import cn.flc.bk.ActiveScope
import cn.flc.bk.Catalog
import cn.flc.bk.importLock
import cn.flc.bk.recordingId
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class LoadedLyrics(
    val timeline: LyricTimeline,
    val offsetKey: String,
    val settings: LyricSettings,
    val settingsRevision: Int = 0,
    val display: LyricDisplay? = null
)

internal val LyricSettingsRevision = MutableStateFlow(0)

/** All surfaces use the same text policy, independent of layout, timing and caption visibility. */
internal suspend fun LyricDisplay.render(settings: LyricSettings) =
    render(settings.script, settings.segmentLyrics, settings.showProfanity)

internal class LyricDocument(val offsetKey: String, timeline: LyricTimeline, val online: Boolean = false,
                             val privateCopy: Boolean = false) : LyricRead {
    private val display = LyricDisplay(timeline)
    private val fullDisplay = LyricDisplay(timeline, fullScreen = true)

    /** Reapply appearance without reading the source again. Clear only an exposed copy that
     * now needs masking, on the observer's dispatcher before waiting for the display worker.
     * The empty view carries the new policy and version key but cannot render the original.
     */
    suspend fun view(
        context: Context, revision: Int, previouslyUnmasked: Boolean = false, fullScreen: Boolean = false,
        protect: suspend (LoadedLyrics) -> Unit = {}
    ): LoadedLyrics {
        val settings = withContext(Dispatchers.IO) {
            // A failed commit is visible in SharedPreferences until its rollback finishes.
            importLock.withLock { readLyricSettings(context, offsetKey, fullScreen) }
        }
        if (previouslyUnmasked && !settings.showProfanity) {
            protect(LoadedLyrics(LyricTimeline(emptyList()), offsetKey, settings, revision))
        }
        val renderer = if (fullScreen) fullDisplay else display
        return LoadedLyrics(renderer.render(settings), offsetKey, settings, revision, renderer)
    }
}

internal class LyricInput(
    val version: String, val text: String, val online: Boolean = false, val privateCopy: Boolean = false,
    val refresh: (suspend () -> LyricInput?)? = null
) {
    /** A provider must have supplied fresh bytes before its content digest can authorize reuse.
     * Online IDs are not content digests. Never revive an expired online result from a pane hint.
     */
    fun checkedDocument(key: String, previous: LyricDocument?, hint: LyricDocument?): LyricRead {
        fun matches(document: LyricDocument) = document.offsetKey == key &&
            document.online == online && document.privateCopy == privateCopy
        previous?.takeIf(::matches)?.let { return it }
        if (!online && !privateCopy && hint != null && matches(hint)) return hint
        val timeline = parseLyrics(text)
        return if (timeline.lines.isEmpty()) LyricUnavailable("暂无同步歌词")
        else LyricDocument(key, timeline, online, privateCopy)
    }
}

private val sourceCache = lazy {
    SharedLyricSource(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
        Log.w("Lyrics", "read failed: " + it.javaClass.simpleName)
    }
}
private val sources by sourceCache

/** Editing a private copy alone does not need to create a playback source or start a read. */
internal fun forgetLyricSource(session: ActiveScope, track: Track) {
    if (sourceCache.isInitialized()) sources.forget(session, track)
}

/** Share source changes and failures. Each surface owns its local progress observer.
 * Late reads or ICU conversions cannot update a replacement account, track or version.
 */
internal suspend fun observeLyrics(
    context: Context, track: Track, revision: Int,
    retainedUnmasked: Boolean = false, fullScreen: Boolean = false,
    hint: LyricDocument? = null,
    onVerified: ((LyricDocument, () -> Boolean) -> Unit)? = null,
    display: suspend (LoadedLyrics?, LyricUnavailable?) -> Unit
) {
    val observer = currentCoroutineContext().job
    val session = Catalog.active.value ?: return
    val scopedId = "${session.owner}:${track.recordingId}"
    fun selected() = session === Catalog.active.value && session.login?.client === Account.client &&
        revision == Catalog.lyricRevision.value && track.sharesLyricsWith(Playback.state.value.current)
    fun visible(change: LyricRead) = selected() && Playback.state.value.current == track && sources.current(change)
    val changes = sources.observe(session, track, revision, ::selected) { previous ->
        withContext(Dispatchers.IO) {
            if (!selected()) throw CancellationException("Lyric source changed")
            val source = Catalog.lyrics(track)
            ensureActive()
            if (!selected()) throw CancellationException("Lyric source changed")
            val key = lyricOffsetKey(scopedId, source.version)
            val initial = source.checkedDocument(key, previous, hint)
            val refresh = source.refresh
            if (refresh == null || initial !is LyricDocument) initial else LyricUpdate(initial) {
                withContext(Dispatchers.IO) update@{
                    if (!selected()) return@update null
                    val update = refresh() ?: return@update null
                    val updatedKey = lyricOffsetKey(scopedId, update.version)
                    update.checkedDocument(updatedKey, null, null) as? LyricDocument
                }
            }
        }
    }
    // Each window can be at a different point in the refresh, including after a lifecycle stop.
    var unmasked = retainedUnmasked
    combine(changes, LyricSettingsRevision) { change, style -> change to style }.collectLatest { (change, style) ->
        if (!visible(change) || style != LyricSettingsRevision.value) return@collectLatest
        // A pending file check cancels the old floating progress observer. A clock tick,
        // settings change or cached online document never enters this state on its own.
        if (change !is LyricDocument) {
            unmasked = false
            display(null, change as? LyricUnavailable)
            return@collectLatest
        }
        val loaded = try {
            change.view(context, style, unmasked, fullScreen) { blank ->
                if (visible(change) && style == LyricSettingsRevision.value) {
                    unmasked = false
                    display(blank, null)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("Lyrics", "display failed: " + e.javaClass.simpleName)
            null
        }
        if (visible(change) && style == LyricSettingsRevision.value) {
            // Keep this guard with the foreground controls only. It must not be retained
            // by a scrub preview or a document reused after a new permission check.
            if (loaded != null) onVerified?.invoke(change) { observer.isActive && visible(change) }
            unmasked = loaded?.settings?.showProfanity == true
            display(loaded, if (loaded == null) LyricUnavailable("歌词暂时无法显示") else null)
        }
    }
}
