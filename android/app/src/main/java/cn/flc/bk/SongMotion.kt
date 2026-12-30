package cn.flc.bk

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.QueueLibraryAction
import cn.flc.bk.player.Track

private val songEase = CubicBezierEasing(.2f, .7f, .2f, 1f)

@Composable
private fun songDuration(default: Int): Int {
    if (!LocalSelectionBackEnabled.current || !LocalPlayerMotion.current) return 0
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return if (lifecycle.isAtLeast(Lifecycle.State.STARTED)) motionDuration(default) else 0
}

/** A new query that yields the same occurrences, a background refresh, or a restored
 * preference must not replay the entrance. Only identity tokens survive between edits.
 */
internal class SongEdits {
    private var order: SongOrder? = null
    private var text = ""
    private var local = false
    private var result: Any? = null

    fun replace(sort: SongOrder, query: String, matched: Boolean, token: Any): Boolean {
        val changed = result != null && result !== token && (sort != order || text != query || matched != local)
        order = sort
        text = query
        local = matched
        result = token
        return changed
    }
}

/** Use a single drawing clock for the new viewport. Off-screen, retained and prefetched
 * items get no layers. Never translate the click target, clone a row or animate its key.
 */
internal class SongReveal(val slots: Set<Int>) {
    private val progress = AnimationState(0f)
    val opacity get() = .48f + .52f * progress.value

    suspend fun run(position: LazyListState, duration: Int) {
        val first = position.firstVisibleItemIndex
        val offset = position.firstVisibleItemScrollOffset
        val size = position.layoutInfo.viewportSize
        progress.animateTo(1f, tween(duration, easing = songEase)) {
            if (position.isScrollInProgress || first != position.firstVisibleItemIndex ||
                offset != position.firstVisibleItemScrollOffset || size != position.layoutInfo.viewportSize) {
                cancelAnimation()
            }
        }
    }
}

internal fun Modifier.songReveal(fade: SongReveal?, slot: Int): Modifier {
    if (fade == null || slot !in fade.slots) return this
    return graphicsLayer {
        compositingStrategy = CompositingStrategy.ModulateAlpha
        alpha = fade.opacity
    }
}

/** SongTable reserves the first two slots for controls. Sample once per edit, never
 * subscribe composition to scroll offsets or animation frames. Only rows observe the pulse.
 */
@Composable
internal fun rememberSongReveal(
    position: LazyListState, input: SongListInput, sort: SongOrder, query: String, matched: Boolean,
    rows: List<Track>
): State<SongReveal?> {
    val duration = songDuration(180)
    val previous = remember(position, input) { SongEdits() }
    val token = remember(rows) { Any() }
    val fade = remember(previous) { mutableStateOf<SongReveal?>(null) }
    val text = query.trim()
    LaunchedEffect(previous, sort, text, matched, token, duration) {
        if (!previous.replace(sort, text, matched, token) || duration <= 0 || rows.isEmpty() ||
            position.isScrollInProgress) return@LaunchedEffect
        val view = position.layoutInfo
        val slots = buildSet {
            for (item in view.visibleItemsInfo) {
                if (item.index - 2 in rows.indices && item.offset < view.viewportEndOffset &&
                    item.offset + item.size > view.viewportStartOffset) add(item.index)
            }
        }
        if (slots.isEmpty()) return@LaunchedEffect
        val entering = SongReveal(slots)
        fade.value = entering
        try {
            entering.run(position, duration)
        } finally {
            if (fade.value === entering) fade.value = null
        }
    }
    return fade
}

/** A write may pass through a disabled, pending state before Room or the account
 * confirms membership. Initial reads, failures and switching stores have no pulse.
 */
internal class ConfirmedHeart {
    private var previous: QueueLibraryAction? = null
    fun changed(heart: SongFavorites.Heart): Boolean = when (heart.action) {
        QueueLibraryAction.LikeLocal -> previous == QueueLibraryAction.UnlikeLocal
        QueueLibraryAction.UnlikeLocal -> previous == QueueLibraryAction.LikeLocal
        QueueLibraryAction.LikeCloud -> previous == QueueLibraryAction.UnlikeCloud
        QueueLibraryAction.UnlikeCloud -> previous == QueueLibraryAction.LikeCloud
        else -> false
    }

    fun record(heart: SongFavorites.Heart) {
        if (!heart.updating) previous = heart.action
    }
}

private class HeartPulse {
    val scale = AnimationState(.72f)
    var bounds by mutableStateOf<Rect?>(null)
    var complete by mutableStateOf(false)
}

/** Animate only the ink. Clipping or moving the icon ends this confirmation immediately,
 * including in search grids and version dialogs that do not share a SongTable scroll state.
 */
@Composable
internal fun Modifier.favoriteInk(song: Track, localShelf: Boolean, heart: SongFavorites.Heart): Modifier {
    val history = remember(song.id, song.recordingId, localShelf) { ConfirmedHeart() }
    val pulse = remember(history, heart) { if (history.changed(heart)) HeartPulse() else null }
    SideEffect { history.record(heart) }
    if (pulse == null || pulse.complete) return this
    val duration = songDuration(140)
    if (duration <= 0) {
        SideEffect { pulse.complete = true }
        return this
    }
    // A modifier can join an already measured icon. Its first placement callback may
    // arrive after the first animation frame, so start the clock only once placed.
    if (pulse.bounds != null) LaunchedEffect(pulse, duration) {
        try {
            pulse.scale.animateTo(1f, tween(duration, easing = songEase))
        } finally {
            pulse.complete = true
        }
    }
    return onGloballyPositioned {
        val area = it.boundsInWindow()
        if (area.isEmpty || pulse.bounds?.let { old -> old != area } == true) pulse.complete = true
        pulse.bounds = area
    }.drawWithContent {
        scale(if (pulse.complete) 1f else pulse.scale.value) { this@drawWithContent.drawContent() }
    }
}
