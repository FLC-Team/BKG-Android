package cn.flc.bk.player

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The capsule slides only its two lines of text. Keep the candidate bound to
 * the direction and queue snapshot that own the pointer.
 */
internal class NeighbourSwipe(
    private val live: State<PlaybackState>, private val scope: CoroutineScope,
    private val arrival: MutableState<NeighbourSwipe?>
) {
    private var reset: Job? = null
    var direction by mutableIntStateOf(0)
        private set
    var track by mutableStateOf<Track?>(null)
        private set
    val origin = live.value.current
    private var dragPx by mutableFloatStateOf(0f)
    private var completion by mutableFloatStateOf(0f)
    var ready by mutableStateOf(false)
        private set

    /** Playback can publish the target before the first frame after release. Keep
     * the original animation across both pending and confirmed state changes.
     */
    fun arriving(song: Track) = arrival.value?.takeIf { it !== this && it.track?.id == song.id }

    /** The threshold controls acceptance only. Until release, every pixel of
     * pointer travel translates both labels by exactly one pixel, up to one page.
     */
    fun offset(span: Float, incoming: Boolean): Float {
        val start = dragPx.coerceIn(-span, span)
        val end = -direction * span
        return (if (incoming) start - end else start) + (end - start) * completion
    }

    fun drag(dx: Float, commit: Boolean) {
        reset?.cancel()
        reset = null
        completion = 0f
        if (arrival.value != null) arrival.value = null
        val next = if (dx < 0) 1 else -1
        if (direction != next) {
            direction = next
            track = previewNeighbour(live.value, direction)
        }
        dragPx = dx
        ready = commit
    }

    /** On a valid skip hold the destination until the service publishes its selection.
     * A rejected command must still return to the real song. Cancellation immediately
     * animates back, and a newer gesture owns its own release.
     */
    fun release(motion: Boolean, result: Int) {
        if (direction == 0) return
        reset?.cancel()
        val dispatched = result == -direction && track != null
        ready = dispatched
        if (dispatched) arrival.value = this
        reset = scope.launch {
            if (dispatched) {
                if (motion) animate(0f, 1f, animationSpec = tween(240, easing = controlEase)) { value, _ ->
                    completion = value
                }
                delay(if (motion) 260L else 500L)
                if (arrival.value === this@NeighbourSwipe) arrival.value = null
                ready = false
            }
            if (motion && dragPx != 0f) {
                val start = dragPx
                val settled = completion
                animate(1f, 0f, animationSpec = tween(160, easing = controlEase)) { value, _ ->
                    dragPx = start * value
                    completion = settled * value
                }
            }
            dragPx = 0f
            completion = 0f
            direction = 0
            track = null
        }
    }
}

@Composable
internal fun rememberNeighbourSwipe(state: PlaybackState): NeighbourSwipe {
    val live = rememberUpdatedState(state)
    val scope = rememberCoroutineScope()
    val arrival = remember { mutableStateOf<NeighbourSwipe?>(null) }
    return remember(state.playbackTurn, state.currentIndex, state.mode, state.pending?.id, state.queueRevision,
        state.upcoming, state.failed, state.changingQuality, state.previousRow, state.nextRow) {
        NeighbourSwipe(live, scope, arrival)
    }
}

/** The current label alone sets the size and exposes artist actions. Move the two
 * layers together, keeping a gap between long titles. When the destination is
 * unavailable, show resistance without sliding the current text out of view.
 */
@Composable
internal fun SwipeSongInfo(
    swipe: NeighbourSwipe, motion: Boolean, arriving: NeighbourSwipe?, content: @Composable () -> Unit
) {
    Box(Modifier.fillMaxWidth().clipToBounds()) {
        // When playback adopts the preview, swap which label owns the live
        // controls without changing either label's on-screen position.
        val slide = arriving ?: swipe
        val target = if (arriving != null) arriving.origin else swipe.track
        val instant = !motion && arriving == null && target != null && swipe.ready
        Box(Modifier.fillMaxWidth().graphicsLayer {
            translationX = when {
                !motion -> 0f
                target == null -> swipe.offset(8.dp.toPx(), incoming = false)
                else -> slide.offset(size.width + 12.dp.toPx(), incoming = arriving != null)
            }
            alpha = if (instant) 0f else 1f
        }) { content() }
        if (target != null && (motion || instant)) {
            Column(Modifier.matchParentSize().clearAndSetSemantics { }.graphicsLayer {
                translationX = if (motion) slide.offset(size.width + 12.dp.toPx(), incoming = arriving == null) else 0f
            }, verticalArrangement = Arrangement.Center) {
                Text(target.title, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, lineHeight = 21.sp,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(target.artist.ifBlank { "未知歌手" }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 18.sp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun nextTrackNotice(state: PlaybackState): String? {
    if (!state.approachingEnd(SleepTimer.stopAtEnd)) return null
    return remember(state.playbackTurn, state.queueRevision, state.mode, state.upcoming, state.currentIndex, state.nextRow) {
        previewNeighbour(state, 1)?.takeUnless { it == state.current }?.let { "下一首 · " + it.title }
    }
}
