package cn.flc.bk.player

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collect

/** A pointer drag and the system back gesture share one presentation fraction. Only the
 * original gesture may release it. Reversals settle from the last rendered position.
 */
internal open class PanelMotion(initiallyOpen: Boolean) {
    private val animation = Animatable(if (initiallyOpen) 1f else 0f)
    private var dragPosition by mutableStateOf<Float?>(null)
    private var owner: Any? = null
    var revision by mutableIntStateOf(0)
        private set
    val progress get() = dragPosition ?: animation.value

    fun move(gesture: Any, position: Float) {
        if (!position.isFinite()) return
        if (owner == null) {
            owner = gesture
            revision++
        }
        if (owner === gesture) dragPosition = position.coerceIn(0f, 1f)
    }

    fun release(gesture: Any) {
        if (owner === gesture) {
            owner = null
            revision++
        }
    }

    /** Stop animating while the user owns the panel. An interruption can cancel a gesture
     * between frames, so settle from the last pointer sample before dropping the override.
     */
    suspend fun settle(
        open: Boolean, motion: Boolean, enterMs: Int, exitMs: Int, easing: Easing = FastOutSlowInEasing
    ) {
        if (owner != null) return
        val target = if (open) 1f else 0f
        animation.snapTo(if (motion) progress else target)
        dragPosition = null
        if (animation.value == target) return
        val length = (abs(target - animation.value) * if (open) enterMs else exitMs).roundToInt().coerceAtLeast(85)
        animation.animateTo(target, tween(length, easing = easing))
    }
}

/** Back progress is a preview only. Android cancels collection when the gesture is reversed.
 * Button presses and pre-Android 14 devices deliver an empty stream and commit directly.
 */
@Composable
internal fun PanelBackHandler(enabled: Boolean, panel: PanelMotion?, close: () -> Unit) {
    PanelBackHandler(enabled, panel, { null }, close)
}

/** A nested interaction may reserve Back at gesture start. Do not preview a panel exit or
 * fall through to dismissal if that interaction expires before Android commits the gesture.
 */
@Composable
internal fun PanelBackHandler(
    enabled: Boolean, panel: PanelMotion?, reserve: () -> (() -> Unit)?, close: () -> Unit
) {
    val active by rememberUpdatedState(enabled)
    val current by rememberUpdatedState(panel)
    val capture by rememberUpdatedState(reserve)
    val dismiss by rememberUpdatedState(close)
    PredictiveBackHandler(enabled) { events ->
        val reserved = capture()
        val target = current.takeIf { reserved == null }
        val gesture = Any()
        val start = target?.progress ?: 1f
        try {
            events.collect { event ->
                if (active && target != null && current === target) {
                    target.move(gesture, start * (1f - event.progress.coerceIn(0f, 1f)))
                }
            }
            if (active) (reserved ?: dismiss)()
        } finally {
            target?.release(gesture)
        }
    }
}
