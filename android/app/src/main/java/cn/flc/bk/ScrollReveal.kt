package cn.flc.bk

import android.os.SystemClock
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import cn.flc.bk.player.LocalPlayerMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

private val LocalRevealList = compositionLocalOf<RevealViewport?> { null }
internal val LocalCoverList = compositionLocalOf<LazyListState?> { null }

/** A fling can replace a card faster than its entrance. A quick reversal should
 * immediately return even a just-recycled card to the finger, without a second fade.
 */
internal class RevealMotion {
    private var movedAt = -1L
    private var direction = 0
    private var directUntil = 0L

    fun moved(rows: Int, pixels: Int, density: Float, now: Long): Boolean {
        val elapsed = now - movedAt
        val next = if (rows != 0) rows.compareTo(0) else pixels.compareTo(0)
        val reversed = movedAt >= 0 && elapsed < 350 && next != direction
        // Use distance per millisecond, independent of 60/90/120 Hz displays.
        val fast = abs(rows) > 1 || rows == 0 && movedAt >= 0 && elapsed in 1..80 &&
            abs(pixels) > 1.6f * density * elapsed
        if (reversed || fast) directUntil = now + 120
        movedAt = now
        direction = next
        return now < directUntil
    }
}

/** Sample each new position once across all titles and cards, outside composition.
 * Comparing indices first also handles a direction change across variable-height rows.
 */
internal class RevealViewport(val state: LazyListState, private val density: Float) {
    private val motion = RevealMotion()
    private var row = -1
    private var offset = 0
    private var direct = false

    fun followDirectly(): Boolean {
        val first = state.firstVisibleItemIndex
        val pixels = state.firstVisibleItemScrollOffset
        if (first != row || pixels != offset) {
            direct = row >= 0 && state.isScrollInProgress &&
                motion.moved(first - row, pixels - offset, density, SystemClock.uptimeMillis())
            row = first
            offset = pixels
        }
        return direct && state.isScrollInProgress
    }
}

/** Create one history per list, outside its lazy items. A newly composed card must
 * inherit the direction and speed of the other cards on the same horizontal shelf.
 */
@Composable
internal fun rememberRevealViewport(state: LazyListState): RevealViewport {
    val density = LocalDensity.current.density
    return remember(state, density) { RevealViewport(state, density) }
}

/** Pass the existing list down to titles and cards. No composition reads the scroll offset. */
@Composable
internal fun RevealColumn(
    modifier: Modifier = Modifier, state: LazyListState, contentPadding: PaddingValues,
    content: LazyListScope.() -> Unit
) {
    val active = LocalSelectionBackEnabled.current && LocalPlayerMotion.current && motionDuration(600) > 0
    val viewport = if (active) rememberRevealViewport(state) else null
    CompositionLocalProvider(LocalRevealList provides viewport, LocalCoverList provides state) {
        LazyColumn(modifier, state, contentPadding, content = content)
    }
}

private class ScrollEntrance {
    private var visible = false
    private var running: Job? = null
    var progress by mutableFloatStateOf(1f)
        private set

    /** Prefetch, initial placement and changing data while stationary must not start a fade. */
    fun placed(inView: Boolean, scrolling: Boolean, direct: Boolean, scope: CoroutineScope) {
        if (visible == inView && (!direct || running == null)) return
        visible = inView
        running?.cancel()
        running = null
        if (!visible || !scrolling || direct) {
            progress = 1f
            return
        }
        progress = 0f
        running = scope.launch {
            animate(0f, 1f, animationSpec = tween(600, easing = LinearOutSlowInEasing)) { value, _ ->
                progress = value
            }
        }
    }
}

/** Sample actual clipped bounds, including multiple cards in one tall lazy item. Move only
 * the drawing so the 30 physical pixels cannot shift the visibility check or touch targets.
 */
@Composable
internal fun Modifier.scrollReveal(horizontal: RevealViewport? = null): Modifier {
    val list = LocalRevealList.current ?: return this
    val entry = remember(list, horizontal) { ScrollEntrance() }
    val scope = rememberCoroutineScope()
    return onGloballyPositioned {
        val direct = list.followDirectly() || horizontal?.followDirectly() == true
        // A tall lazy item can keep a clipped title mounted throughout a reversal.
        // Track its exit even in direct mode so the next deliberate scroll can reveal it.
        entry.placed(it.isAttached && !it.boundsInWindow().isEmpty,
            list.state.isScrollInProgress || horizontal?.state?.isScrollInProgress == true, direct, scope)
    }.drawWithContent {
        // Keep translation outside the layer so hit testing stays put. The card itself
        // can reuse its recorded drawing while the render layer fades as a group.
        val progress = entry.progress
        if (progress >= 1f) drawContent()
        else if (progress > 0f) translate(top = (1f - progress) * 30f) {
            this@drawWithContent.drawContent()
        }
    }.graphicsLayer { alpha = entry.progress }
}
