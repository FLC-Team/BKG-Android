@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package cn.flc.bk

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

/** Route numbers survive process recreation and do not double as keyboard indices. */
private enum class MainTab(val route: Int, val title: String, val symbol: Int) {
    Home(0, "首页", R.drawable.bk_sidebar_home),
    Music(2, "音乐", R.drawable.bk_music),
    Mine(3, "我的", R.drawable.bk_profile)
}

private val phoneTabs = listOf(MainTab.Home, MainTab.Mine)

@Composable
internal fun motionDuration(default: Int): Int =
    if (LocalWindowMotion.current && LocalWindowInfo.current.isWindowFocused)
        LocalDesktopStyle.current.transitionMs ?: default else 0

/** Follow the selected item's physical centre, including RTL and multi-line rail labels.
 * Only a change of destination animates. Measuring, scrolling and resizing must remain exact.
 */
@Composable
private fun Modifier.selectionMarker(rail: Boolean, selected: Int?, center: Float?, duration: Int): Modifier {
    val color = MaterialTheme.colorScheme.primary
    if (selected == null || center == null) return this
    val position = remember(rail) { Animatable(center) }
    var previous by remember(rail) { mutableIntStateOf(selected) }
    LaunchedEffect(selected, center, duration) {
        val slide = previous != selected && duration > 0
        previous = selected
        if (slide) position.animateTo(center, tween(duration)) else position.snapTo(center)
    }
    return drawWithContent {
        drawContent()
        val at = if (duration == 0) center else position.value
        val length = 20.dp.toPx()
        val thickness = 3.dp.toPx()
        val edge = if (layoutDirection == LayoutDirection.Rtl) 0f else size.width - thickness
        val start = if (rail) Offset(edge, at - length / 2f) else Offset(at - length / 2f, size.height - thickness)
        drawRoundRect(color, start, if (rail) Size(thickness, length) else Size(length, thickness),
            CornerRadius(thickness / 2f))
    }
}

/** Phone and tablet share destination semantics. Keyboard focus can move without navigating.
 * In the rail, let Android move up/down to the menu, search and personal playlists as well.
 */
@Composable
internal fun MainNavigation(selected: Int?, rail: Boolean, expanded: Boolean = false, choose: (Int) -> Unit) {
    val duration = motionDuration(300)
    val destinations = if (rail) MainTab.entries else phoneTabs
    val route = if (!rail && selected == 2) 3 else selected
    val current = destinations.indexOfFirst { it.route == route }.takeIf { it >= 0 }
    val activate = { index: Int -> choose(destinations[index].route) }
    val centers = remember(rail, expanded) { destinations.map { mutableStateOf<Float?>(null) } }
    val requesters = remember(rail) { destinations.map { FocusRequester() } }
    val inputs = rememberTabKeys(requesters, current, rail)
    val center = current?.let { centers.getOrNull(it)?.value }
    val group = Modifier.fillMaxWidth().selectableGroup().focusProperties {
        enter = { current?.let { requesters.getOrNull(it) } ?: FocusRequester.Default }
    }.focusGroup().selectionMarker(rail, current, center, duration)

    @Composable
    fun item(i: Int, slot: Modifier) {
        val keys = inputs[i]
        var focused by remember { mutableStateOf(false) }
        val position = slot.onPlaced {
            val p = it.positionInParent()
            centers[i].value = if (rail) p.y + it.size.height * .5f else p.x + it.size.width * .5f
        }
        val input = position.focusRequester(requesters[i]).onFocusChanged {
            focused = it.isFocused
            if (!focused) keys.reset()
        }.tabInput(keys, i, requesters, activate, rail)
        NavItem(destinations[i], current == i, expanded, duration, focused, input) { activate(i) }
    }
    if (rail) {
        Column(group, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            destinations.indices.forEach { item(it, Modifier.fillMaxWidth()) }
        }
    } else {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
            val width = minOf(66.dp, maxWidth / destinations.size)
            Row(group.padding(bottom = 5.dp), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                destinations.indices.forEach { item(it, Modifier.width(width)) }
            }
        }
    }
}

@Composable
private fun NavItem(tab: MainTab, selected: Boolean, expanded: Boolean, duration: Int, focused: Boolean,
                    modifier: Modifier, action: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val weight = if (selected) FontWeight.Medium else FontWeight.Normal
    val target = if (selected) c.primary else c.onSurfaceVariant
    val tint = if (selected) c.primary.copy(.1f) else Color.Transparent
    val color = if (duration > 0) animateColorAsState(target, tween(duration), label = "导航颜色").value else target
    val fill = if (duration > 0) animateColorAsState(tint, tween(duration), label = "导航底色").value else tint
    val shape = LocalDesktopStyle.current.pill(22)
    val outline = if (focused) Modifier.border(2.dp, c.onSurface, shape) else Modifier
    val box = modifier.clip(shape).background(fill).then(outline)
        .selectable(selected, role = Role.Tab, onClick = action)
    if (expanded) {
        Row(box.heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            PageIcon(painterResource(tab.symbol), null, tint = color)
            Text(tab.title, Modifier.padding(start = 12.dp), color,
                fontWeight = weight)
        }
    } else {
        Column(box.heightIn(min = 52.dp).padding(horizontal = 2.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            PageIcon(painterResource(tab.symbol), null, tint = color)
            Text(tab.title, color = color, fontSize = 11.sp, lineHeight = 16.sp,
                fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A phone opens the collection as a child of My Music. Tablet tabs follow the rail. */
internal fun pageOrder(route: Int, rail: Boolean): Int = when {
    route == 4 -> 5
    route == 2 && !rail -> 4
    else -> route
}

/** Secondary tabs keep registering shared elements with their containing page. */
@Composable
internal fun DestinationPage(destination: Int, modifier: Modifier, visible: Boolean, content: @Composable () -> Unit) {
    PageElements(destination, visible, modifier, inherit = true) { content() }
}
