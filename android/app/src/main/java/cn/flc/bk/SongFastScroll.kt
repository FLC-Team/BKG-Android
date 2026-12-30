package cn.flc.bk

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.LocalPlayerMotion
import kotlin.math.abs
import kotlin.math.roundToInt

/** Work in loaded song indices, excluding variable-height page headers and the retry footer. */
internal fun fastSongIndex(fraction: Float, count: Int): Int =
    (fraction.coerceIn(0f, 1f) * (count - 1).coerceAtLeast(0)).roundToInt()

/** A thumb travels between *pages*, while its label still spans all song ordinals.
 * Use the same fractional viewport capacity for measuring and seeking. An extra
 * partially clipped row must not change the denominator during every drag.
 */
internal fun fastSongSpan(count: Int, viewport: Int, rowSize: Int): Float =
    (count - viewport.coerceAtLeast(0).toFloat() / rowSize.coerceAtLeast(1))
        .coerceIn(1f, (count - 1).coerceAtLeast(1).toFloat())

private fun SongGestures.span(rowSize: Int): Float {
    val info = position.layoutInfo
    return fastSongSpan(slots.size, info.viewportEndOffset - info.afterContentPadding, rowSize)
}

private fun SongGestures.fraction(): Float {
    if (seekIndex >= 0) return seekIndex.toFloat() / (slots.size - 1)
    if (!position.canScrollForward) return 1f
    val info = position.layoutInfo
    val top = info.visibleItemsInfo.firstOrNull { it.index - first in slots.indices } ?: return 0f
    val partial = (-top.offset.toFloat() / top.size.coerceAtLeast(1)).coerceIn(0f, 1f)
    return ((top.index - first + partial) / span(top.size)).coerceIn(0f, 1f)
}

/** Stop the thumb's 28dp hit radius before the 48dp floating button and its 8dp inset.
 * Search has a single header and no button. In RTL the thumb is on the other side.
 */
private fun SongGestures.railLength(height: Float, density: Float, rtl: Boolean): Float =
    (height - (if (rtl || first != 2) 72 else 124) * density).coerceAtLeast(0f)

/** Hit-test on the parent instead of covering the menu buttons with a transparent view.
 * Only a vertical drag starting on the thumb wins. Horizontal edge gestures pass through.
 */
@Composable
internal fun Modifier.songFastInput(host: SongGestures): Modifier {
    if (host.slots.size < 40) return this
    val feedback = rememberGestureFeedback()
    val scrollRate = LocalScrollFrameRate.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return pointerInput(host, rtl, scrollRate) {
        awaitEachGesture {
            val down = awaitFirstDown(false, PointerEventPass.Initial)
            val rail = host.railLength(size.height.toFloat(), density, rtl)
            val fromEnd = if (rtl) down.position.x else size.width - down.position.x
            if (host.open != null || host.range != null || down.type != PointerType.Touch ||
                fromEnd > 28.dp.toPx() || rail < 60.dp.toPx() ||
                !host.position.canScrollForward && !host.position.canScrollBackward) return@awaitEachGesture
            val start = host.fraction()
            if (abs(down.position.y - (36.dp.toPx() + start * rail)) > 28.dp.toPx()) return@awaitEachGesture
            // Hold the scale for this gesture, even if a different row height comes into view.
            val rowSize = host.position.layoutInfo.visibleItemsInfo
                .firstOrNull { it.index - host.first in host.slots.indices }?.size ?: 66.dp.roundToPx()
            val span = host.span(rowSize)
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    if (!host.seeking) {
                        if (!change.pressed || change.uptimeMillis - down.uptimeMillis >=
                            viewConfiguration.longPressTimeoutMillis) break
                        if (delta.getDistance() < viewConfiguration.touchSlop) continue
                        if (abs(delta.y) < abs(delta.x) * 1.5f) break
                        feedback(GestureCue.Hold)
                    }
                    change.consume()
                    val target = fastSongIndex(start + delta.y / rail, host.slots.size)
                    if (target != host.seekIndex) {
                        if (host.seeking && target / 10 != host.seekIndex / 10) feedback(GestureCue.Tick)
                        host.seekIndex = target
                        scrollRate?.moved()
                        when (target) {
                            0 -> host.position.requestScrollToItem(0)
                            host.slots.lastIndex -> host.position.requestScrollToItem(host.first + target)
                            else -> {
                                val page = span * target / host.slots.lastIndex
                                val row = page.toInt()
                                host.position.requestScrollToItem(host.first + row, ((page - row) * rowSize).roundToInt())
                            }
                        }
                    }
                    if (!change.pressed) break
                }
            } finally {
                host.seekIndex = -1
            }
        }
    }
}

@Composable
internal fun SongFastScroll(host: SongGestures, modifier: Modifier) {
    val scrollable by remember(host) { derivedStateOf {
        host.position.canScrollBackward || host.position.canScrollForward
    } }
    if (!scrollable) return
    val motion = LocalPlayerMotion.current && LocalWindowMotion.current
    val alpha by animateFloatAsState(if (host.seeking || host.position.isScrollInProgress) .92f else .32f,
        tween(if (motion) motionDuration(180) else 0), label = "列表滚动条")
    val color = MaterialTheme.colorScheme.primary
    val index = host.seekIndex
    Box(modifier.fillMaxSize().drawBehind {
        val length = host.railLength(size.height, density, layoutDirection == LayoutDirection.Rtl)
        if (length < 60.dp.toPx()) return@drawBehind
        val width = if (host.seeking) 8.dp.toPx() else 5.dp.toPx()
        val inset = 4.dp.toPx()
        val x = if (layoutDirection == LayoutDirection.Rtl) inset else size.width - inset - width
        drawRoundRect(color, Offset(x, 12.dp.toPx() + length * host.fraction()), Size(width, 48.dp.toPx()),
            CornerRadius(width), alpha = alpha)
    }, contentAlignment = Alignment.CenterEnd) {
        if (index >= 0) {
            Surface(Modifier.padding(end = 28.dp).clearAndSetSemantics {}, shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer, shadowElevation = 3.dp) {
                Text("第 ${index + 1} 首 / ${host.slots.size}", Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
