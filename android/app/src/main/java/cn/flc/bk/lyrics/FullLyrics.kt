package cn.flc.bk.lyrics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Job
import kotlinx.coroutines.job

/** Owned by one full player, never by the application or the track. Only an existing successful
 * observer may stay attached behind the cover. A file grant always needs a new provider read.
 */
internal class FullLyrics {
    var loaded by mutableStateOf<LoadedLyrics?>(null, referentialEqualityPolicy())
        private set
    var notice by mutableStateOf<LyricUnavailable?>(null)
        private set
    var attempt by mutableIntStateOf(0)
        private set
    private var reader by mutableStateOf<Reader?>(null)
    val reading get() = reader != null
    private var document: LyricDocument? = null
    var verification by mutableStateOf<() -> Boolean>({ false })
        private set

    fun wants(showing: Boolean, covered: Boolean, style: Int): Boolean {
        if (showing) return !covered || reader != null
        val source = document ?: return false
        return (source.online || source.privateCopy) && current(style)
    }

    fun confirmed() = loaded?.display != null && loaded?.offsetKey == document?.offsetKey &&
        reader != null && verification()
    fun current(style: Int): Boolean = loaded?.settingsRevision == style && confirmed()

    /** Only an already verified online or private copy may finish a track-change fade.
     * Documents reached via a revocable provider grant disappear immediately.
     */
    fun canFade(style: Int): Boolean = current(style) && document?.let { it.online || it.privateCopy } == true

    /** A distinct ticket rejects delayed callbacks even if an identical song is opened again. */
    inner class Reader(val hint: LyricDocument?, val job: Job?) {
        fun confirm(source: LyricDocument, valid: () -> Boolean) {
            if (reader !== this) return
            document = source
            verification = valid
        }

        fun publish(value: LoadedLyrics?, problem: LyricUnavailable?): Boolean {
            if (reader !== this) return false
            if (value?.display != null && (value.offsetKey != document?.offsetKey || !verification())) return false
            if (value?.display == null) {
                verification = { false }
                document = null
            }
            // Keep the version key for an open editor but never its old text while checking.
            loaded = if (value == null && problem == null) loaded?.emptyView() else value
            notice = problem
            return true
        }

        fun close() {
            if (reader === this) clear(keepHint = true)
        }
    }

    fun open(job: Job? = null): Reader = Reader(document, job).also { reader = it }

    fun retry() {
        if (notice?.instrumental != false) return
        clear()
        attempt++
    }

    fun clear(keepHint: Boolean = false) {
        val previous = reader
        reader = null
        // Do not wait for the next composition after ON_PAUSE. There may be no frames.
        if (!keepHint) previous?.job?.cancel()
        verification = { false }
        // Only the parsed external document may survive a short return to the cover.
        if (!keepHint || document?.online == true || document?.privateCopy == true) document = null
        loaded = if (keepHint) null else loaded?.emptyView()
        notice = null
    }
}

internal fun LoadedLyrics.emptyView() = if (display == null) this
    else copy(timeline = LyricTimeline(emptyList()), display = null)

/** The observer sits outside the animated pages. It has no playback position, clock or layout.
 * A new foreground epoch is necessary even for a pause and resume between two compositions.
 */
@Composable
internal fun ObserveFullLyrics(
    page: FullLyrics, active: Boolean, showing: Boolean, covered: Boolean, style: Int,
    observe: suspend FullLyrics.Reader.() -> Unit
) {
    var epoch by remember(page) { mutableStateOf<Any?>(null) }
    LifecycleResumeEffect(page, active) {
        if (active) epoch = Any()
        onPauseOrDispose {
            epoch = null
            page.clear()
        }
    }
    val requested = active && epoch != null && page.wants(showing, covered, style)
    val latest by rememberUpdatedState(observe)
    val generation = epoch
    LaunchedEffect(page, generation, requested, page.attempt) {
        if (!requested || generation !== epoch) return@LaunchedEffect
        val reader = page.open(coroutineContext.job)
        try {
            latest(reader)
        } finally {
            reader.close()
        }
    }
}
