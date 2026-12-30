package cn.flc.bk

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.Track
import cn.flc.bk.player.rememberTouchExploration
import kotlin.math.abs

internal class OpenSongActions(val owner: Any, val side: Int) {
    var inside = -1L
}

internal class SongGestures(
    val position: LazyListState, val selection: SongSelection, val slots: List<Track>, val first: Int,
    val favorites: SongFavorites?, val localShelf: Boolean
) {
    val selecting = selection.ids.isNotEmpty()
    var open by mutableStateOf<OpenSongActions?>(null)
    var coverPress: Long = -1L
    var creditPress: Long = -1L
    var range by mutableStateOf<SongSelectionRange?>(null)
    var pointerY = 0f
    var seekIndex by mutableIntStateOf(-1)
    val seeking by derivedStateOf(structuralEqualityPolicy()) { seekIndex >= 0 }

    fun close(owner: Any) {
        if (open?.owner === owner) open = null
    }

    fun rowAt(y: Float): Int? {
        val info = position.layoutInfo
        val line = y.coerceIn(0f, (info.viewportSize.height - 1).coerceAtLeast(0).toFloat()) +
            info.viewportStartOffset
        val item = info.visibleItemsInfo.firstOrNull { line >= it.offset && line < it.offset + it.size }
        return item?.let { it.index - first }?.takeIf { it in slots.indices }
    }
}

internal val LocalSongGestures = compositionLocalOf<SongGestures?> { null }
internal val LocalFixedSongTitle = compositionLocalOf { false }

/** Only the visible check zone can start a range. Taps and long presses still
 * belong to the existing row, and a vertical swipe on the title always scrolls.
 */
@Composable
internal fun BoxScope.SongSelectionBadge(host: SongGestures, checked: Boolean) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.matchParentSize().pointerInput(host) {
        awaitEachGesture {
            val press = awaitFirstDown(false, PointerEventPass.Initial)
            if (press.type == PointerType.Touch) host.coverPress = press.uptimeMillis
        }
    }.clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(26.dp).background(colors.surface, CircleShape).padding(2.dp)
            .background(if (checked) colors.primary else colors.surfaceVariant, CircleShape),
            contentAlignment = Alignment.Center) {
            if (checked) PageIcon(Icons.Default.Check, null, Modifier.size(16.dp), tint = colors.onPrimary)
        }
    }
}

internal fun rangeScrollSpeed(y: Float, height: Float, edge: Float): Float {
    val band = edge.coerceAtMost(height / 3f)
    if (band <= 0f) return 0f
    return when {
        y < band -> -(1f - y / band)
        y > height - band -> 1f - (height - y) / band
        else -> 0f
    }.coerceIn(-1f, 1f)
}

/** Keep the pointer owner on the list while the origin row is recycled. Preview
 * a single interval until release. A second finger or cancelled event discards it.
 */
@Composable
private fun Modifier.songListInput(host: SongGestures, current: () -> Boolean): Modifier {
    val view = LocalView.current
    val check by rememberUpdatedState(current)
    val feedback = rememberGestureFeedback()
    val density = LocalDensity.current
    val range = host.range
    LaunchedEffect(host, range, density) {
        if (range == null) return@LaunchedEffect
        val edge = with(density) { 52.dp.toPx() }
        var time = withFrameNanos { it }
        while (host.range === range && check() && view.hasWindowFocus()) {
            val next = withFrameNanos { it }
            val seconds = (next - time).coerceIn(0, 50_000_000) / 1_000_000_000f
            time = next
            val speed = rangeScrollSpeed(host.pointerY, host.position.layoutInfo.viewportSize.height.toFloat(), edge)
            if (speed != 0f && host.position.scrollBy(seconds * speed * density.density * 320f) != 0f) {
                host.rowAt(host.pointerY)?.let { if (range.extend(it)) feedback(GestureCue.Tick) }
            }
        }
    }
    return pointerInput(host) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val open = host.open
            if (open != null) {
                val outside = open.inside != down.uptimeMillis
                if (outside) {
                    host.open = null
                    // A tap outside the exposed actions closes them without starting another song.
                    down.consume()
                }
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (!change.pressed) {
                        if (outside) change.consume()
                        break
                    }
                    val d = change.position - down.position
                    if (d.getDistance() > viewConfiguration.touchSlop) {
                        if (abs(d.x) > abs(d.y)) {
                            change.consume()
                            host.open = null
                        }
                        break
                    }
                }
                return@awaitEachGesture
            }
            if (!host.selecting || host.coverPress != down.uptimeMillis || down.type != PointerType.Touch ||
                host.position.isScrollInProgress || !check()) return@awaitEachGesture
            val start = host.rowAt(down.position.y) ?: return@awaitEachGesture
            val selection = host.selection
            if (host.slots[start].id !in selection.visible.ids) return@awaitEachGesture
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed || !view.hasWindowFocus() || !check()) break
                    if (host.range == null) {
                        if (!change.pressed || change.uptimeMillis - down.uptimeMillis >=
                            viewConfiguration.longPressTimeoutMillis) break
                        val d = change.position - down.position
                        if (d.getDistance() < viewConfiguration.touchSlop) continue
                        if (abs(d.y) < abs(d.x) * 1.3f) break
                        host.range = SongSelectionRange(selection.ids, host.slots, selection.visible.ids, start)
                        feedback(GestureCue.Hold)
                    }
                    change.consume()
                    host.pointerY = change.position.y
                    val preview = host.range ?: break
                    host.rowAt(host.pointerY)?.let { if (preview.extend(it)) feedback(GestureCue.Tick) }
                    if (!change.pressed) {
                        if (event.type == PointerEventType.Release) selection.applyRange(preview)
                        break
                    }
                }
            } finally {
                host.range = null
            }
        }
    }
}

/** The full header scrolls away with the list. A compact bar recovers the title and
 * actions on a short reverse scroll, without resizing or repositioning the viewport.
 */
internal class SongBarScroll(private val density: Float) : NestedScrollConnection {
    var visible by mutableStateOf(false)
    private var travel = 0f
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput) move(consumed.y)
        return Offset.Zero
    }
    fun move(dy: Float) {
        if (dy == 0f) {
            return
        }
        travel = if (dy * travel < 0f) dy else travel + dy
        if (travel > density * 9f) visible = true
        if (travel < -density * 18f) visible = false
    }
}

/** One gesture owner per list, shared by catalog results and library/detail rows.
 * Controls remain accessible through the original menu and selection actions.
 */
@Composable
internal fun SongGestureList(
    position: LazyListState, selection: SongSelection, slots: List<Track>, first: Int,
    favorites: SongFavorites?, localShelf: Boolean, current: () -> Boolean,
    toolbar: (@Composable () -> Unit)? = null, content: @Composable () -> Unit
) {
    val active = LocalSelectionBackEnabled.current && !rememberTouchExploration() && slots.isNotEmpty()
    val focused = LocalWindowInfo.current.isWindowFocused
    val host = remember(position, selection, slots, favorites, localShelf, first) {
        SongGestures(position, selection, slots, first, favorites, localShelf)
    }
    val prefs = LocalGesturePreferences.current
    val scrolling by remember(position) { derivedStateOf { position.isScrollInProgress } }
    LaunchedEffect(active, focused, host, scrolling, prefs) {
        if (!active || !focused || scrolling) host.open = null
    }
    BackHandler(active && host.open != null) { host.open = null }
    val density = LocalDensity.current.density
    val bar = remember(position, density, selection) { SongBarScroll(density) }
    val away by remember(position, first) { derivedStateOf {
        position.firstVisibleItemIndex >= first || position.canScrollBackward &&
            position.firstVisibleItemScrollOffset >= position.layoutInfo.viewportSize.height
    } }
    val duration = if (LocalPlayerMotion.current) motionDuration(155) else 0
    if (LocalSelectionBackEnabled.current && focused) OnReselectTab {
        host.open = null
        position.scrollSongsTo(0, duration > 0)
    }
    val input = if (active && focused) Modifier.songFastInput(host).songListInput(host, current).nestedScroll(bar)
        else Modifier
    Box(Modifier.fillMaxSize().then(input)) {
        CompositionLocalProvider(LocalSongGestures provides host.takeIf { active }) { content() }
        if (active && slots.size >= 40) {
            SongFastScroll(host, Modifier.align(Alignment.CenterEnd))
        }
        if (toolbar != null) {
            // A fling or restored position can land hundreds of rows from the header.
            // Keep a title reachable at rest unless the parent already provides one.
            val showTitle = bar.visible || (!LocalFixedSongTitle.current && !scrolling)
            AnimatedVisibility(LocalSelectionBackEnabled.current && slots.isNotEmpty() && !host.selecting &&
                host.open == null && !host.seeking && away && showTitle,
                enter = slideInVertically(tween(duration)) { -it } + fadeIn(tween(duration)),
                exit = slideOutVertically(tween(duration)) { -it } + fadeOut(tween(duration))) {
                Surface(shape = MaterialTheme.shapes.large, tonalElevation = 3.dp, shadowElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    toolbar()
                }
            }
        }
        if (active && !host.selecting && !away && !scrolling &&
            (prefs.swipeLeft != SongSwipeAction.Disabled || prefs.swipeRight != SongSwipeAction.Disabled)) {
            GestureHint("song-list", "左右滑动歌曲可快捷操作", Modifier.align(Alignment.BottomCenter))
        }
    }
}
