package cn.flc.bk.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.Catalog
import cn.flc.bk.lyrics.LoadedLyrics
import cn.flc.bk.lyrics.LyricSettingsRevision
import cn.flc.bk.lyrics.timingPreview
import java.util.IdentityHashMap

private const val MAX_CUE = 192

/** Borrow the exact display object already loaded by the lyric pane in this window.
 * No new source reader, saved UI state, plaintext copy or per-frame subscription.
 */
internal class ScrubLyrics(private val revision: Int) {
    private var closed = false
    private var displayed by mutableStateOf<LoadedLyrics?>(null, referentialEqualityPolicy())
    private val leading = IdentityHashMap<String, Int>()

    fun show(source: Int, value: LoadedLyrics?) {
        if (closed || source != revision || displayed === value) return
        leading.clear()
        displayed = value
    }

    fun discardStaleStyle(style: Int) {
        if (displayed?.settingsRevision != style) show(revision, null)
    }

    fun close() {
        show(revision, null)
        closed = true
    }

    /** Long repeated timestamp rows share the same String. Cache only the first non-space
     * offset per long source string, including -1 for a wholly blank annotation.
     */
    private fun excerpt(text: String): String? {
        if (text.length <= MAX_CUE) return text.takeUnless { it.isBlank() }
        val start = leading.getOrPut(text) { text.indexOfFirst { !it.isWhitespace() } }
        if (start < 0) return null
        if (text.length - start <= MAX_CUE) return text.substring(start)
        val end = start + MAX_CUE
        return text.substring(start, if (text[end - 1].isHighSurrogate()) end - 1 else end) + "…"
    }

    /** Calibration and instrumental breaks follow the timing editor. Bound measured text even
     * if an imported document consists of a single large paragraph.
     */
    fun cue(time: Long, source: Int, style: Int): String? {
        val view = displayed ?: return null
        if (source != revision || style != view.settingsRevision) return null
        val settings = view.settings
        val cue = view.timeline.timingPreview(time, settings.offset, words = false) ?: return null
        val line = cue.line
        val text = excerpt(line.text)
            ?: line.translation.takeIf { settings.translation }?.let(::excerpt)
            ?: line.reading.takeIf { settings.reading }?.let(::excerpt)
            ?: return null
        return "${cue.label} · $text"
    }
}

/** Rotation, re-login, a new listen, replacement permission and foreground return all need
 * a fresh successful lyric display. A paused Activity may still be composed in another window.
 */
@Composable
internal fun rememberScrubLyrics(track: Track, turn: Long, active: Boolean, revision: Int, style: Int): ScrubLyrics? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val stage by lifecycle.currentStateAsState()
    val account by Catalog.active.collectAsState()
    if (!active || stage != Lifecycle.State.RESUMED || account?.isCurrentSession() != true) return null
    val buffer = remember(account, track, turn, revision) { ScrubLyrics(revision) }
    DisposableEffect(lifecycle, buffer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) buffer.show(revision, null)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            buffer.close()
        }
    }
    LaunchedEffect(buffer, style) { buffer.discardStaleStyle(LyricSettingsRevision.value) }
    return buffer
}

/** A passive card never competes for the cover's tap or swipe. */
@Composable
internal fun ScrubCue(text: String, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.widthIn(max = 440.dp).fillMaxWidth(.92f), contentAlignment = Alignment.Center) {
        if (maxHeight >= 44.dp) Text(text,
            Modifier.background(Color.Black.copy(alpha = .84f), RoundedCornerShape(16.dp))
                .padding(horizontal = 16.dp, vertical = 8.dp),
            color = Color.White, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            maxLines = if (maxHeight < 88.dp) 1 else 2, overflow = TextOverflow.Ellipsis)
    }
}
