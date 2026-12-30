package cn.flc.bk.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import cn.flc.bk.pullDismiss
import cn.flc.bk.LocalGesturePreferences
import cn.flc.bk.GestureCue
import cn.flc.bk.SHEET_DIM
import cn.flc.bk.rememberGestureFeedback
import cn.flc.bk.sheetBackground
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal enum class QueuePlacement { Bottom, Side, Pinned, Fold }
internal val LocalQueuePlacement = compositionLocalOf { QueuePlacement.Bottom }
internal val LocalQueueActive = compositionLocalOf { true }
private val LocalQueueMotion = compositionLocalOf<PanelMotion?> { null }

private class QueuePull(val move: (Float) -> Unit, val end: (Boolean) -> Unit)
private val LocalQueuePull = compositionLocalOf<QueuePull?> { null }

internal fun Modifier.queuePullToClose(enabled: Boolean): Modifier = composed {
    val pull = LocalQueuePull.current ?: return@composed this
    pullDismiss(enabled, pull.move, pull.end)
}

/** Search handles the first Back on its own. A pinned or separated queue has no scrim to slide. */
@Composable
internal fun QueueBackHandler(enabled: Boolean, close: () -> Unit) {
    PanelBackHandler(enabled, LocalQueueMotion.current, close)
}

/** Moving a single live pane through a fold does not always change the window width. */
@Composable
internal fun FixedQueue(
    placement: QueuePlacement, lowPower: Boolean, modifier: Modifier, content: @Composable (Modifier) -> Unit
) {
    val motion = rememberPlayerMotion(lowPower, rememberTouchExploration()) && LocalWindowInfo.current.isWindowFocused
    CompositionLocalProvider(LocalQueuePlacement provides placement, LocalPlayerMotion provides motion) {
        content(modifier.sheetBackground())
    }
}

/** Keep a dedicated grip during search and in side drawers. */
@Composable
internal fun QueueGrip(
    side: Boolean, direction: Int, extent: Int, panel: PanelMotion, motion: Boolean,
    active: Boolean, close: () -> Unit
) {
    val dismiss by rememberUpdatedState(close)
    val sensitivity = LocalGesturePreferences.current.sensitivity
    val feedback = rememberGestureFeedback()
    Box(Modifier.fillMaxWidth().height(24.dp)
        .pointerInput(side, direction, extent, motion, active, sensitivity) {
            if (!active || extent <= 0) return@pointerInput
            val threshold = minOf(56.dp.toPx(), extent * .23f) * sensitivity
            val axis = if (side) PlayerAxis.Horizontal else PlayerAxis.Vertical
            awaitEachGesture {
                val initial = awaitFirstDown()
                val drag = PlayerDrag(viewConfiguration.touchSlop)
                val from = panel.progress
                var delta = Offset.Zero
                var pulsed = false
                try {
                    while (true) {
                        val point = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (point.id != initial.id || point.isConsumed) break
                        // The panel moves between frames. Both positions of this event use
                        // the current transform, unlike the original local down coordinate.
                        delta += point.position - point.previousPosition
                        drag.move(delta.x * direction, delta.y)
                        if (point.changedToUp()) {
                            if (drag.axis == axis && drag.released(threshold) == 1) {
                                point.consume()
                                dismiss()
                            }
                            break
                        }
                        if (!point.pressed) break
                        if (drag.axis != axis) continue
                        point.consume()
                        if (!pulsed && drag.distance >= threshold) {
                            pulsed = true
                            feedback(GestureCue.Threshold)
                        }
                        if (motion) panel.move(drag, from - drag.distance.coerceAtLeast(0f) / extent)
                    }
                } finally {
                    panel.release(drag)
                }
            }
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.width(42.dp).height(4.dp).background(
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .36f), CircleShape))
    }
}

/** Mount the one movable queue only while sliding or visible. The pinned slot and the
 * secondary fold pane own it exclusively when active. Keep it in the parent's composition.
 */
@Composable
internal fun BoxScope.QueueOverlay(
    visible: Boolean, side: Boolean, height: Dp, lowPower: Boolean, close: () -> Unit,
    content: @Composable (Modifier) -> Unit
) {
    val panel = remember { PanelMotion(false) }
    val mounted by remember(panel) { derivedStateOf { panel.progress > 0f } }
    if (!visible && !mounted) return
    val motion = rememberPlayerMotion(lowPower, rememberTouchExploration()) && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(visible, motion, panel.revision) {
        panel.settle(visible, motion, enterMs = 300, exitMs = 225)
    }
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val colors = MaterialTheme.colorScheme
    val short = height < 360.dp
    var extent by remember(side) { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = panel.progress }
        .background(Color.Black.copy(SHEET_DIM)).clearAndSetSemantics { }
        .focusProperties { canFocus = false }.clickable(enabled = visible, onClick = close))
    val area = if (side) Modifier.align(Alignment.CenterEnd).width(380.dp).fillMaxHeight()
        else Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(if (short) 1f else .86f)
    val shape = if (side) RoundedCornerShape(topStart = 26.dp, bottomStart = 26.dp)
        else RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    Surface(area.onSizeChanged { extent = if (side) it.width else it.height }.graphicsLayer {
        val hidden = 1f - panel.progress
        translationX = if (side) direction * size.width * hidden else 0f
        translationY = if (side) 0f else size.height * hidden
    }.inactivePlayer(!visible), shape = shape, color = Color.Transparent, contentColor = colors.onSurface) {
        val placement = if (side) QueuePlacement.Side else QueuePlacement.Bottom
        val token = remember(panel) { Any() }
        val latestClose by rememberUpdatedState(close)
        val pull = remember(panel, extent, motion, visible, side) {
            if (!visible || side || extent <= 0) null else QueuePull(
                { distance -> if (motion) panel.move(token, 1f - distance / extent) },
                { done ->
                    panel.release(token)
                    if (done) latestClose()
                })
        }
        CompositionLocalProvider(LocalQueueActive provides visible, LocalQueueMotion provides panel.takeIf { motion },
            LocalQueuePlacement provides placement, LocalQueuePull provides pull, LocalPlayerMotion provides (visible && motion)) {
            Column(Modifier.sheetBackground()) {
                if (!short) QueueGrip(side, direction, extent, panel, motion, visible, close)
                content(Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}
