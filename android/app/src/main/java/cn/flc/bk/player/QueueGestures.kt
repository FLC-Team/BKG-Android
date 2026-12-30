package cn.flc.bk.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cn.flc.bk.GestureCue
import cn.flc.bk.LocalGesturePreferences
import cn.flc.bk.rememberGestureFeedback
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Headers and dividers never belong to either reorder range. */
internal fun queueRange(index: Int, prefix: Int, count: Int): IntRange? = when (index) {
    in 1 until (prefix - 1) -> 1 until (prefix - 1)
    in prefix until prefix + count -> prefix until prefix + count
    else -> null
}

internal fun queueSwipeArmed(x: Float, y: Float, threshold: Float) =
    x <= -threshold && -x > abs(y) * 1.6f

/** Install after the row's clickable. On the Main pass, child buttons and credits have
 * first refusal. Cancel a horizontal drag that the list did not claim (notably right
 * swipes, and swipes while editing is unavailable) before it can end as a play tap.
 */
internal fun Modifier.queueTapGuard(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown()
        while (true) {
            val change = awaitPointerEvent().changes.singleOrNull() ?: break
            if (change.id != down.id || change.isConsumed) break
            val delta = change.position - down.position
            if (abs(delta.x) > viewConfiguration.touchSlop && abs(delta.x) > abs(delta.y)) {
                change.consume()
                break
            }
            if (!change.pressed) break
        }
    }
}

/** Drag state is held by the list. Recycling the original row during edge scrolling
 * must not lose the finger, accidentally tap a replacement row, or commit early.
 */
internal class QueueTouch {
    var creditPress = Long.MIN_VALUE
    var origin by mutableIntStateOf(-1)
    var target by mutableIntStateOf(-1)
    var swipe by mutableFloatStateOf(0f)
    var armed by mutableStateOf(false)
    var y by mutableFloatStateOf(0f)
    var rowHeight by mutableIntStateOf(0)
    val dragging get() = target >= 0
    val busy get() = origin >= 0

    fun shift(index: Int): Float = when {
        !dragging -> 0f
        index > origin && index <= target -> -rowHeight.toFloat()
        index < origin && index >= target -> rowHeight.toFloat()
        else -> 0f
    }

    fun clear() {
        origin = -1
        target = -1
        swipe = 0f
        armed = false
    }
}

/** Scrollable artist credits retain their own horizontal drag at both ends. */
internal fun Modifier.queueCreditGuard(touch: QueueTouch?): Modifier {
    if (touch == null) return this
    return pointerInput(touch) {
        awaitEachGesture {
            val contact = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            touch.creditPress = contact.uptimeMillis
        }
    }
}

/** Horizontal intent must win before the platform long-press timeout. A vertical
 * move before that deadline always belongs to the list or its parent bottom sheet.
 */
@Composable
internal fun Modifier.queueGestures(
    touch: QueueTouch, list: LazyListState, prefix: Int, count: Int, enabled: Boolean,
    onMove: (QueueEdit.Move) -> Unit, onSwipe: (Int) -> Unit
): Modifier {
    val window = LocalWindowInfo.current
    if (!enabled || !window.isWindowFocused || rememberTouchExploration()) return this
    val feedback = rememberGestureFeedback()
    val factor = LocalGesturePreferences.current.sensitivity
    val move by rememberUpdatedState(onMove)
    val swipe by rememberUpdatedState(onSwipe)
    val density = LocalDensity.current
    val layout = LocalLayoutDirection.current
    val left = WindowInsets.systemGestures.getLeft(density, layout)
    val right = WindowInsets.systemGestures.getRight(density, layout)
    return pointerInput(touch, list, prefix, count, factor, layout, left, right) {
        coroutineScope {
            val initial = PointerEventPass.Initial
            val slop = viewConfiguration.touchSlop
            val edge = 42.dp.toPx()
            val speed = 420.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (touch.creditPress == down.uptimeMillis) return@awaitEachGesture
                if (down.type != PointerType.Touch || list.isScrollInProgress) return@awaitEachGesture
                val info = list.layoutInfo.visibleItemsInfo.firstOrNull {
                    down.position.y >= it.offset && down.position.y < it.offset + it.size
                } ?: return@awaitEachGesture
                val from = info.index
                val range = queueRange(from, prefix, count) ?: return@awaitEachGesture
                val priority = from < prefix
                val controls = (if (priority) 96.dp else 48.dp).toPx()
                val rtl = layout == LayoutDirection.Rtl
                if (down.position.x < maxOf(left.toFloat(), if (rtl) controls else 24.dp.toPx()) ||
                    down.position.x > size.width - maxOf(right.toFloat(), if (rtl) 24.dp.toPx() else controls))
                    return@awaitEachGesture
                val distance = minOf(92.dp.toPx() * factor, size.width * .42f).coerceAtLeast(52.dp.toPx())
                var edgeScroll: Job? = null
                var pulsed = false
                var dragged = false
                var pointer = down.position.y
                val centerOffset = info.offset + info.size / 2f - pointer
                fun updateTarget() {
                    touch.y = pointer + centerOffset
                    val candidate = list.layoutInfo.visibleItemsInfo.filter { it.index in range }
                        .minByOrNull { abs(it.offset + it.size / 2f - touch.y) } ?: return
                    if (candidate.index != touch.target) {
                        touch.target = candidate.index
                        feedback(GestureCue.Tick)
                    }
                }
                try {
                    var first: PointerInputChange? = null
                    val intent = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        while (first == null) {
                            val p = awaitPointerEvent(initial).changes.singleOrNull() ?: return@withTimeoutOrNull false
                            if (p.id != down.id || p.isConsumed || !p.pressed) return@withTimeoutOrNull false
                            val delta = p.position - down.position
                            if (delta.getDistance() <= slop) continue
                            if (delta.x >= -slop || -delta.x <= abs(delta.y) * 1.6f) return@withTimeoutOrNull false
                            first = p
                        }
                        true
                    }
                    if (intent == false || !window.isWindowFocused) return@awaitEachGesture
                    if (intent == null && range.first == range.last) {
                        // A long hold on the only entry has no possible target. Releasing
                        // must not unexpectedly replay the current song or clear a pause.
                        while (true) {
                            val event = awaitPointerEvent(initial)
                            event.changes.forEach { it.consume() }
                            if (event.changes.none { it.pressed }) break
                        }
                        return@awaitEachGesture
                    }
                    touch.origin = from
                    if (intent == null) {
                        touch.target = from
                        touch.rowHeight = info.size
                        touch.y = pointer + centerOffset
                        feedback(GestureCue.Hold)
                        edgeScroll = launch {
                            var previous = withFrameNanos { it }
                            while (isActive) {
                                val now = withFrameNanos { it }
                                val seconds = (now - previous).coerceIn(0L, 50_000_000L) / 1_000_000_000f
                                previous = now
                                if (!touch.dragging) break
                                if (!dragged) continue
                                val bounds = list.layoutInfo
                                val scroll = when {
                                    pointer < edge && touch.target > range.first -> -speed * (1f - pointer / edge)
                                    pointer > bounds.viewportEndOffset - edge && touch.target < range.last ->
                                        speed * (1f - (bounds.viewportEndOffset - pointer) / edge)
                                    else -> 0f
                                }
                                if (scroll != 0f && list.scrollBy(scroll.coerceIn(-speed, speed) * seconds) != 0f) updateTarget()
                            }
                        }
                    }
                    while (true) {
                        val p = first ?: awaitPointerEvent(initial).changes.singleOrNull() ?: break
                        first = null
                        if (p.id != down.id || p.isConsumed || !window.isWindowFocused) break
                        val released = p.changedToUp() && currentEvent.type == PointerEventType.Release
                        p.consume()
                        if (touch.dragging) {
                            pointer = p.position.y
                            if (abs(pointer - down.position.y) > slop) dragged = true
                            if (dragged) updateTarget()
                            if (released && dragged && touch.target != from && pointer in 0f..size.height.toFloat() &&
                                p.position.x in 0f..size.width.toFloat()) {
                                move(QueueEdit.Move(from - range.first, touch.target - range.first, priority))
                            }
                        } else {
                            val delta = p.position - down.position
                            touch.swipe = delta.x.coerceIn(-distance - 24.dp.toPx(), 0f)
                            touch.armed = queueSwipeArmed(delta.x, delta.y, distance)
                            if (touch.armed && !pulsed) {
                                pulsed = true
                                feedback(GestureCue.Threshold)
                            }
                            if (released && touch.armed) swipe(from)
                        }
                        if (!p.pressed) break
                    }
                } finally {
                    edgeScroll?.cancel()
                    touch.clear()
                }
            }
        }
    }
}

/** Directly track horizontal motion. Only the return and the gap between neighbors
 * are interpolated. The child still owns its tap and all keyboard/reader semantics.
 */
@Composable
internal fun QueueGestureRow(
    index: Int, priority: Boolean, motion: Boolean, touch: QueueTouch,
    modifier: Modifier, content: @Composable (Modifier) -> Unit
) {
    val moving = touch.origin == index
    val offset = if (moving) touch.swipe else 0f
    val shift = touch.shift(index)
    val gap = if (motion) animateFloatAsState(shift, tween(130), label = "队列让位").value else shift
    var returnX by remember { mutableFloatStateOf(0f) }
    if (!moving && returnX != 0f) LaunchedEffect(motion) {
        if (!motion) returnX = 0f
        else androidx.compose.animation.core.animate(returnX, 0f, animationSpec = tween(145)) { v, _ -> returnX = v }
    }
    if (moving) SideEffect { returnX = offset }
    val x = if (moving || !motion) offset else returnX
    val palette = MaterialTheme.colorScheme
    val density = LocalDensity.current
    // QueueSong already clips the row. Only displaced items need extra layers.
    val shiftLayer = if (gap == 0f && !moving) Modifier else Modifier.graphicsLayer {
        translationY = gap
        alpha = if (moving && touch.dragging) 0f else 1f
    }
    val mask = if (x == 0f) Modifier else Modifier.clip(RoundedCornerShape(16.dp))
    Box(modifier.fillMaxWidth().then(shiftLayer).then(mask)) {
        if (x < 0f) Box(Modifier.matchParentSize().wrapContentWidth(AbsoluteAlignment.Right)) {
            Box(Modifier.width(with(density) { (-x).toDp() }).fillMaxHeight()
                .background(if (moving && touch.armed) palette.error else palette.errorContainer)
                .clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
                if (-x >= with(density) { 38.dp.toPx() }) Text(if (priority) "取消插播" else "移除",
                    maxLines = 1, style = MaterialTheme.typography.labelMedium,
                    color = if (moving && touch.armed) palette.onError else palette.onErrorContainer)
            }
        }
        content(if (x == 0f) Modifier else Modifier.graphicsLayer { translationX = x })
    }
}

@Composable
internal fun BoxScope.QueueDragPreview(touch: QueueTouch, row: QueueRow, list: LazyListState) {
    val height = with(LocalDensity.current) { touch.rowHeight.toDp() }
    Surface(modifier = Modifier.fillMaxWidth().height(height).graphicsLayer {
        translationY = (touch.y - touch.rowHeight / 2f).coerceIn(0f,
            (list.layoutInfo.viewportSize.height - touch.rowHeight).coerceAtLeast(0).toFloat())
    }.clearAndSetSemantics { }, shape = RoundedCornerShape(16.dp), shadowElevation = 5.dp,
        color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            cn.flc.bk.Cover(row.song, Modifier.size(38.dp).clip(RoundedCornerShape(9.dp)))
            Text(row.song.title, Modifier.padding(start = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
