package cn.flc.bk

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.rememberTouchExploration
import kotlin.math.abs

/** Take only the unused downward distance after the child reaches the top. Reverse drags
 * pay this distance back before scrolling content. Flings and cancelled fingers never close.
 */
internal class PullDismiss(
    private val threshold: Float,
    private val speed: Float,
    private val moved: (Float) -> Unit,
    private val release: (Boolean) -> Unit,
    private val tick: () -> Unit
) : NestedScrollConnection {
    private var tracking = false
    private var eligible = false
    private var engaged = false
    private var pulsed = false
    private var distance = 0f

    fun start() {
        tracking = true
        eligible = false
        pulsed = false
    }

    fun direction(dx: Float, dy: Float, slop: Float) {
        if (!tracking || eligible || maxOf(abs(dx), abs(dy)) < slop) return
        eligible = dy > abs(dx) * 1.25f
        if (!eligible) tracking = false
    }

    private fun change(delta: Float): Offset {
        val before = distance
        engaged = true
        distance = (distance + delta).coerceAtLeast(0f)
        if (distance >= threshold && !pulsed) {
            pulsed = true
            tick()
        }
        moved(distance)
        return Offset(0f, distance - before)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (tracking && eligible && source == NestedScrollSource.UserInput && available.y < 0f && distance > 0f)
            change(available.y) else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (tracking && eligible && source == NestedScrollSource.UserInput && available.y > 0f)
            change(available.y) else Offset.Zero

    fun end(up: Boolean, velocity: Float = 0f) {
        val commit = tracking && eligible && up && (distance >= threshold ||
            (distance >= threshold * .38f && velocity > speed))
        tracking = false
        if (engaged) release(commit)
        engaged = false
        distance = 0f
        pulsed = false
    }
}

/** Observe a physical up independently of the scrollable's fling callback, which can also
 * be dispatched after a cancellation. Never steal events from a nested slider or reorder.
 */
internal fun Modifier.pullDismiss(
    enabled: Boolean, moved: (Float) -> Unit, release: (Boolean) -> Unit
): Modifier = composed {
    val feedback = rememberGestureFeedback()
    val threshold = LocalGesturePreferences.current.sensitivity
    val density = LocalDensity.current
    val active = enabled && LocalWindowInfo.current.isWindowFocused && !rememberTouchExploration()
    val move by rememberUpdatedState(moved)
    val finish by rememberUpdatedState(release)
    val pull = remember(threshold, density, feedback) {
        PullDismiss(with(density) { 58.dp.toPx() } * threshold, density.density * 1000f,
            { move(it) }, { finish(it) }, { feedback(GestureCue.Threshold) })
    }
    if (!active) return@composed this
    nestedScroll(pull).pointerInput(pull) {
        awaitEachGesture {
            val start = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val tracker = VelocityTracker()
            tracker.addPosition(start.uptimeMillis, Offset.Zero)
            var total = Offset.Zero
            pull.start()
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val point = event.changes.singleOrNull() ?: break
                    if (point.id != start.id) break
                    total += point.position - point.previousPosition
                    tracker.addPosition(point.uptimeMillis, total)
                    pull.direction(total.x, total.y, viewConfiguration.touchSlop)
                    if (!point.pressed) {
                        // Compose represents a platform CANCEL as a consumed synthetic release.
                        pull.end(event.type == PointerEventType.Release && point.changedToUp() &&
                            total.y > abs(total.x) * 1.15f,
                            tracker.calculateVelocity().y)
                        break
                    }
                }
            } finally {
                pull.end(false)
            }
        }
    }
}
