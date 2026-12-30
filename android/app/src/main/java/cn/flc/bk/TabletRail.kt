package cn.flc.bk

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay

private val compactRail = 60.dp
private val openRail = 180.dp
private val railEase = CubicBezierEasing(.25f, .1f, .25f, 1f)

/** Keep the icon column still while the labels appear. Only pinning moves the page. */
@Composable
private fun Modifier.railWidth(expanded: Boolean, gap: Dp = 0.dp): Modifier {
    val target = if (expanded) openRail else compactRail
    val duration = motionDuration(300)
    val width = animateDpAsState(target, tween(duration, easing = railEase), label = "侧栏宽度")
    return layout { measurable, constraints ->
        val px = ((if (duration == 0) target else width.value) + gap).roundToPx()
            .coerceIn(constraints.minWidth, constraints.maxWidth)
        val child = measurable.measure(constraints.copy(minWidth = px, maxWidth = px))
        layout(px, child.height) { child.place(0, 0) }
    }
}

@Composable
internal fun RailInset(pinned: Boolean, gap: Dp) {
    Spacer(Modifier.railWidth(pinned, gap * 2))
}

private class RailStyle(
    val active: String?, val expanded: Boolean, val labelAlpha: State<Float>,
    val height: Dp, val fixed: Boolean, val keys: TabKeys, val endpoints: List<FocusRequester>
)

private val LocalRail = compositionLocalOf<RailStyle> { error("Rail row outside tablet navigation") }

@Composable
internal fun RailIcon(resource: Int) {
    Icon(painterResource(resource), null, Modifier.size(24.dp))
}

/** Icon-only items retain their accessible name, focus and touch target. Selection
 * is drawn by the single marker on the parent, including for virtualized playlists.
 */
@Composable
internal fun RailRow(
    key: String, label: String, action: () -> Unit, modifier: Modifier = Modifier,
    tab: Boolean = false, muted: Boolean = false, icon: @Composable () -> Unit
) {
    val style = LocalRail.current
    val color = MaterialTheme.colorScheme
    val selected = key == style.active
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val tint = when {
        selected -> color.primary
        hovered -> color.onSurface
        else -> color.onSurfaceVariant
    }
    val name = if (!style.expanded && key != "pin") Modifier.semantics { contentDescription = label } else Modifier
    // Only the focused row sees key events. Share a single window focus reset
    // across virtualized rows and never target an off-screen focus requester.
    val self = remember { FocusRequester() }
    val endpoints = if (style.fixed) style.endpoints else listOf(self)
    val row = modifier.fillMaxWidth().height(style.height).then(name)
        .focusRequester(self).onFocusChanged {
            if (focused && !it.isFocused) style.keys.reset()
            focused = it.isFocused
        }
        .then(if (focused) Modifier.border(2.dp, color.primary) else Modifier)
        .then(if (hovered) Modifier.background(color.onSurface.copy(alpha = .06f)) else Modifier)
        .tabInput(style.keys, 0, endpoints, { action() }, rail = true)
    val button = if (key == "pin") row.clickable(interaction, LocalIndication.current, role = Role.Button, onClick = action)
        else row.selectable(selected, interaction, LocalIndication.current, role = if (tab) Role.Tab else Role.Button, onClick = action)
    CompositionLocalProvider(LocalContentColor provides if (muted) tint.copy(alpha = .65f) else tint) {
        Row(button, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(compactRail), contentAlignment = Alignment.Center) { icon() }
            if (style.expanded) Text(label, Modifier.weight(1f).padding(end = 10.dp)
                .graphicsLayer { alpha = style.labelAlpha.value },
                fontSize = LocalDesktopStyle.current.fontSize("sm", 14),
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Fixed items report their actual centres. The middle list can dispose any row,
 * so locate its selected item by stable key in the current viewport only.
 */
private class RailPositions {
    val fixed = mutableStateMapOf<String, Float>()
    var listTop by mutableFloatStateOf(0f)

    fun anchor(key: String) = Modifier.onPlaced {
        fixed[key] = it.positionInParent().y + it.size.height / 2f
    }
}

@Composable
private fun BoxScope.RailIndicator(positions: RailPositions, scroll: LazyListState) {
    val style = LocalRail.current
    val active = style.active ?: return
    val center by remember(style.fixed, active, positions, scroll) {
        derivedStateOf {
            val pinned = if (style.fixed) positions.fixed[active] else null
            pinned ?: scroll.layoutInfo.let { layout ->
                val row = layout.visibleItemsInfo.firstOrNull { it.key == active } ?: return@let null
                val y = row.offset + row.size / 2f
                if (y < layout.viewportStartOffset || y > layout.viewportEndOffset) null else positions.listTop + y
            }
        }
    }
    Box(Modifier.matchParentSize().selectionMarker(true, active, center, motionDuration(300)))
}

@Composable
private fun RailDivider(space: Dp) {
    HorizontalDivider(Modifier.padding(horizontal = 15.dp, vertical = space),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .35f))
}

/** Touch toggles a persistent pin at every tablet width. Pointer and keyboard
 * previews float over the page and cannot change the pin or the current page.
 */
@Composable
internal fun TabletRail(
    pinned: Boolean, pin: (Boolean) -> Unit, gap: Dp,
    destination: Int?, navigate: (Int) -> Unit, profile: RailProfileTarget,
    data: RailLibrary, choose: (Int) -> Unit, create: () -> Unit, open: (ShelfLink) -> Unit,
    account: () -> Unit, settings: () -> Unit, avatar: @Composable () -> Unit,
    modifier: Modifier = Modifier, accountOpen: Boolean = false
) {
    val pointer = remember { MutableInteractionSource() }
    val over by pointer.collectIsHoveredAsState()
    val focused = LocalWindowInfo.current.isWindowFocused
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    var inside by remember { mutableStateOf(false) }
    val keyFocus = inside && keyboard
    var blocked by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(false) }
    LaunchedEffect(over, keyFocus, focused, pinned, blocked) {
        if ((!over && !keyFocus) || !focused) blocked = false
        preview = false
        if (focused && over && !blocked && !pinned && !keyFocus) {
            delay(300)
            preview = true
        }
    }
    val expanded = pinned || focused && !blocked && (keyFocus || over && preview)
    val label = when {
        pinned -> "已固定"
        expanded -> "点击固定"
        else -> "已收起"
    }
    val scroll = rememberLazyListState()
    val positions = remember { RailPositions() }
    val endpoints = remember { listOf(FocusRequester(), FocusRequester()) }
    val keys = rememberTabKeys(endpoints, null, rail = true).first()
    val fade = animateFloatAsState(if (expanded) 1f else 0f, tween(motionDuration(200)), label = "侧栏文字")
    val shape = LocalDesktopStyle.current.sidebar(15)
    val color = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.padding(start = gap).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
        // Short split windows can be smaller than the four fixed buttons. In that
        // case keep every action reachable in a single list, without shrinking hit areas.
        val height = minOf((maxHeight - 16.dp).coerceAtLeast(0.dp), maxOf(508.dp, maxHeight * .6f))
        val row = if (height < 480.dp) 48.dp else 54.dp
        val fixed = height >= 280.dp
        val space = if (height < 480.dp) 3.dp else 8.dp
        val active = if (accountOpen) "account" else data.activeKey(destination, profile)
        Surface(Modifier.height(height).railWidth(expanded).hoverable(pointer)
            .onFocusChanged { inside = it.hasFocus }
            .onPreviewKeyEvent {
                when {
                    it.key == Key.Escape && expanded && !pinned -> {
                        blocked = true
                        true
                    }
                    else -> false
                }
            }.focusGroup(),
            shape = shape, color = color.surface, shadowElevation = 10.dp,
            border = BorderStroke(1.dp, color.outlineVariant)) {
            CompositionLocalProvider(LocalRail provides RailStyle(active, expanded, fade, row, fixed, keys, endpoints)) {
                val toggle: @Composable () -> Unit = {
                    RailRow("pin", label, {
                        if (pinned) blocked = over || keyFocus
                        pin(!pinned)
                    }, Modifier.semantics {
                        contentDescription = "展开或收起侧栏"
                        stateDescription = if (expanded && !pinned) "悬停预览" else label
                    }) { Icon(Icons.Default.Menu, null) }
                }
                val home: @Composable () -> Unit = {
                    RailRow("home", "主页", { navigate(0) },
                        (if (fixed) positions.anchor("home") else Modifier).focusRequester(endpoints.first()), tab = true) {
                        RailIcon(R.drawable.bk_sidebar_home)
                    }
                }
                val user: @Composable () -> Unit = {
                    RailRow("account", "账号", account,
                        if (fixed) positions.anchor("account") else Modifier, icon = avatar)
                }
                val options: @Composable () -> Unit = {
                    RailRow("settings", "设置", settings,
                        (if (fixed) positions.anchor("settings") else Modifier).focusRequester(endpoints.last())) {
                        RailIcon(R.drawable.bk_sidebar_settings)
                    }
                }
                Box(Modifier.fillMaxSize().padding(vertical = if (height < 480.dp) 5.dp else 10.dp)) {
                    Column(Modifier.fillMaxSize()) {
                        if (fixed) {
                            toggle()
                            RailDivider(space)
                            home()
                            RailDivider(space)
                        }
                        LazyColumn(Modifier.weight(1f).fillMaxWidth()
                            .onPlaced { positions.listTop = it.positionInParent().y }, state = scroll) {
                            if (!fixed) {
                                item("pin") { toggle() }
                                item("home") { home() }
                            }
                            item("music") {
                                RailRow("music", "我的音乐", { navigate(2) }, tab = true) { RailIcon(R.drawable.bk_music) }
                            }
                            item("shelf:6") {
                                RailRow("shelf:6", "我喜欢", { if (data.signedIn) choose(6) else account() },
                                    muted = !data.signedIn) { RailIcon(R.drawable.bk_sidebar_favorite) }
                            }
                            item("mine") {
                                RailRow("mine", "我的", { navigate(3) }, tab = true) { RailIcon(R.drawable.bk_profile) }
                            }
                            libraryRail(data, expanded, choose, create, open)
                            if (!fixed) {
                                item("account") { user() }
                                item("settings") { options() }
                            }
                        }
                        if (fixed) {
                            RailDivider(space)
                            user()
                            options()
                        }
                    }
                    RailIndicator(positions, scroll)
                }
            }
        }
    }
}
