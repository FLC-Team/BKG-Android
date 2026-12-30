package cn.flc.bk

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private val compactRail = 76.dp
private val openRail = 184.dp
private val railGap = 10.dp
private val railEase = CubicBezierEasing(.25f, .1f, .25f, 1f)

/** A hover preview floats over the page. Only an explicit pin reserves more width.
 * Observe the animation at measure time to avoid recomposing the browser on each frame.
 */
@Composable
internal fun RailInset(pinned: Boolean) {
    val target = if (pinned) openRail else compactRail
    val duration = motionDuration(300)
    val space = animateDpAsState(target, tween(duration, easing = railEase), label = "侧栏留白")
    Spacer(Modifier.layout { measurable, constraints ->
        val width = ((if (duration == 0) target else space.value) + railGap).roundToPx()
        val child = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
        layout(width, child.height) { child.place(0, 0) }
    })
}

/** PC uses a 300 ms hover dwell. Losing focus cancels the timer. A manual collapse
 * under a stationary pointer stays collapsed until the next entry.
 */
@Composable
internal fun TabletRail(
    wide: Boolean, pinned: Boolean, pin: (Boolean) -> Unit,
    destination: Int?, navigate: (Int) -> Unit, search: () -> Unit,
    library: @Composable () -> RailLibrary, choose: (Int) -> Unit,
    create: () -> Unit, open: (ShelfLink) -> Unit, modifier: Modifier = Modifier
) {
    val pointer = remember { MutableInteractionSource() }
    val over by pointer.collectIsHoveredAsState()
    val focused = LocalWindowInfo.current.isWindowFocused
    var blocked by remember(wide) { mutableStateOf(false) }
    var preview by remember(wide) { mutableStateOf(false) }
    LaunchedEffect(over, wide, focused, pinned, blocked) {
        if (!over || !focused) blocked = false
        preview = false
        if (wide && focused && over && !blocked && !pinned) {
            delay(300)
            preview = true
        }
    }
    val expanded = wide && (pinned || over && focused && preview && !blocked)
    val data = if (expanded) library() else null
    val scroll = rememberLazyListState()
    val duration = motionDuration(300)
    val labels = remember { Animatable(1f) }
    val labelTime = motionDuration(200)
    var last by remember { mutableStateOf(expanded) }
    LaunchedEffect(expanded, labelTime) {
        if (last != expanded && labelTime > 0) {
            last = expanded
            labels.snapTo(0f)
            labels.animateTo(1f, tween(labelTime, easing = railEase))
        } else {
            last = expanded
            labels.snapTo(1f)
        }
    }
    val color = MaterialTheme.colorScheme
    val width = if (expanded) openRail else compactRail
    val size = if (duration > 0) Modifier.animateContentSize(tween(duration, easing = railEase)) else Modifier
    val shape = LocalDesktopStyle.current.sidebar(32)
    val label = when {
        pinned -> "已固定"
        expanded -> "悬停预览"
        else -> "已收起"
    }
    // Keep the toggle reachable even when a long playlist directory is scrolled.
    Column(modifier.padding(start = railGap, top = 14.dp, bottom = 14.dp).fillMaxHeight()
        .clip(shape).background(color.surface).hoverable(pointer, enabled = wide).then(size)
        .width(width).padding(horizontal = 8.dp, vertical = 10.dp)) {
        if (wide) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(LocalDesktopStyle.current.pill(22))
                .semantics {
                    contentDescription = "展开或收起侧栏"
                    stateDescription = label
                }.clickable(role = Role.Button) {
                    if (pinned) blocked = over
                    pin(!pinned)
                }, verticalAlignment = Alignment.CenterVertically) {
                if (expanded) {
                    PageIcon(Icons.Default.Menu, null, Modifier.padding(start = 16.dp, end = 12.dp))
                    Text(if (pinned) "已固定" else "点击固定", color = color.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    PageIcon(Icons.Default.Menu, null)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().graphicsLayer {
            alpha = if (labelTime > 0) .55f + .45f * labels.value else 1f
        }, state = scroll, horizontalAlignment = Alignment.CenterHorizontally) {
            item("navigation") {
                MainNavigation(destination, rail = true, expanded = expanded, choose = navigate)
                Spacer(Modifier.height(12.dp))
                if (expanded) TextButton(search, Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = if (destination == null)
                        color.primary else color.onSurfaceVariant),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                    PageIcon(Icons.Default.Search, null)
                    Text("搜索", Modifier.weight(1f).padding(start = 12.dp))
                } else IconButton(search) { PageIcon(Icons.Default.Search, "搜索") }
            }
            if (data != null) libraryRail(data, choose, create, open)
        }
    }
}
