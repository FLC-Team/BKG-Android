package cn.flc.bk

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.PanelBackHandler
import cn.flc.bk.player.PanelMotion
import cn.flc.bk.player.QueueEscapeKeys
import cn.flc.bk.player.QueueGrip
import cn.flc.bk.player.inactivePlayer
import kotlin.math.roundToInt

internal enum class DetailPlacement(val sourceVisible: Boolean) {
    Source(true), Page(false), Drawer(false), Split(true), Fold(true)
}

/** Width is the usable primary pane from FoldWindow. A separate fold or pinned queue
 * already owns the secondary slot and must never receive a second detail overlay.
 */
internal fun detailPlacement(width: Dp, separated: Boolean, queue: Boolean, hasPage: Boolean) = when {
    !hasPage -> DetailPlacement.Source
    separated -> DetailPlacement.Fold
    width >= 1200.dp -> if (queue) DetailPlacement.Page else DetailPlacement.Split
    width >= 840.dp -> DetailPlacement.Drawer
    else -> DetailPlacement.Page
}

/** Measured after the rail (including its expanded state), not against screenWidthDp. */
internal fun detailDrawerWidth(body: Dp) = (body * .65f).coerceIn(420.dp, 560.dp).coerceAtMost(body)

/** A resize or automatic keyboard focus can pull the partly visible first item flush
 * with the top. Keep the opening anchor until a user interacts with the exposed list.
 */
internal data class SourceLocation(val item: Int, val offset: Int, val columns: Int = 1, val generation: Int = 0)

private class SourceAnchor {
    var saved by mutableStateOf<SourceLocation?>(null)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Modifier.rememberSourcePosition(
    placement: DetailPlacement, list: LazyListState?, search: SearchPosition?
): Modifier {
    if (list == null) return this
    val anchor = remember(list) { SourceAnchor() }
    if (placement == DetailPlacement.Drawer) {
        SideEffect {
            if (anchor.saved == null) {
                anchor.saved = search?.capture() ?: SourceLocation(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
            }
        }
        return this
    }
    val saved = anchor.saved ?: return this
    if (!placement.sourceVisible) return this
    val returning = placement == DetailPlacement.Source
    if (returning) LaunchedEffect(anchor, saved) {
        // Focus relocation runs after the first measure. Even if the offset looked
        // unchanged at commit, a pending bringIntoView can still round it to zero.
        repeat(2) { withFrameNanos { } }
        if (anchor.saved == saved) {
            try {
                if (search == null) list.scrollToItem(saved.item, saved.offset)
                else search.restore(saved)
            } finally {
                anchor.saved = null
            }
        }
    }
    // Do not let automatic focus search select a partly visible song as the
    // outgoing panel is detached. Direct input always cancels the pending restore.
    val restoring = if (returning) focusProperties { enter = { FocusRequester.Cancel } } else this
    return restoring.onPreviewKeyEvent { anchor.saved = null; false }.pointerInput(anchor) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press || event.type == PointerEventType.Scroll) anchor.saved = null
            }
        }
    }
}

/** Keep the source under the sheet. A single host measures the page, split and drawer
 * variants without reattaching a live LazyColumn to another LayoutNode. Only a physical
 * fold moves the content, between two stable hosts in FoldWindow's composition.
 */
@Composable
internal fun DetailPane(
    modifier: Modifier, placement: DetailPlacement, owner: Any?, showing: Boolean,
    back: () -> Unit, details: @Composable (() -> Unit) -> Unit, sourceList: LazyListState?,
    searchPosition: SearchPosition? = null,
    sourceRoute: Int = 0,
    source: @Composable (Boolean) -> Unit
) {
    val drawer = placement == DetailPlacement.Drawer
    val active = drawer && showing
    val motion = active && LocalPlayerMotion.current && LocalWindowInfo.current.isWindowFocused
    val panel = remember(owner, drawer) { PanelMotion(drawer && !motion) }
    var closing by remember(owner) { mutableStateOf(false) }
    val dismiss by rememberUpdatedState(back)
    val close: () -> Unit = {
        if (active && !closing) {
            if (motion) closing = true else dismiss()
        }
    }
    // Register before the movable detail so a selected song or dialog retains its first Back.
    PanelBackHandler(active, panel.takeIf { motion && !closing }, close)
    val activity = LocalOnBackPressedDispatcherOwner.current as? MainActivity
    if (active && activity != null) DisposableEffect(activity, owner) {
        val keys = QueueEscapeKeys()
        activity.detailEscape = keys
        onDispose { if (activity.detailEscape === keys) activity.detailEscape = null }
    }
    val sourcePosition = Modifier.rememberSourcePosition(placement, sourceList, searchPosition)
    LaunchedEffect(panel, motion, closing, panel.revision) {
        panel.settle(drawer && !closing, motion, enterMs = 260, exitMs = 190)
        // Delay the pop until after the last frame. The owner key cancels a stale close
        // when another destination replaces this page while it is sliding away.
        if (closing && panel.progress == 0f) dismiss()
    }
    val colors = MaterialTheme.colorScheme
    val single = placement == DetailPlacement.Source || placement == DetailPlacement.Page
    PageElements(owner ?: sourceRoute, showing && single, modifier,
        order = if (owner == null) sourceRoute else sourceRoute + 1) {
        Row(Modifier.fillMaxSize()) {
            if (placement != DetailPlacement.Page) {
                Box(Modifier.weight(1f).fillMaxHeight().then(sourcePosition).inactivePlayer(drawer).focusGroup()) {
                    CompositionLocalProvider(LocalSelectionBackEnabled provides
                        (owner == null && LocalSelectionBackEnabled.current)) {
                        source(showing && placement.sourceVisible)
                    }
                }
            }
            if (placement == DetailPlacement.Split) VerticalDivider(
                Modifier.padding(vertical = LocalDesktopStyle.current.space("lg", 24)), color = colors.onSurface.copy(.09f))
            if (placement == DetailPlacement.Split) Spacer(Modifier.weight(1.2f))
        }
        if (owner != null) {
            val folded = placement == DetailPlacement.Fold
            val enabled = !closing && (!drawer || active)
            val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
            val window = LocalWindowInfo.current
            val keyboard = LocalInputModeManager.current
            val focus = LocalFocusManager.current
            val first = remember { FocusRequester() }
            var focused by remember { mutableStateOf(false) }
            var extent by remember { mutableIntStateOf(0) }
            LaunchedEffect(owner, drawer, enabled) {
                if (!enabled || !drawer) return@LaunchedEffect
                if (!focused && keyboard.inputMode == InputMode.Touch) focus.clearFocus()
                withFrameNanos { }
                if (window.isWindowFocused && !focused && keyboard.inputMode == InputMode.Keyboard) first.requestFocus()
            }
            if (drawer) Box(Modifier.matchParentSize().graphicsLayer { alpha = panel.progress }.background(Color.Black.copy(.28f))
                .clearAndSetSemantics { }.focusProperties { canFocus = false }.clickable(enabled = enabled, onClick = close))
            val corner = LocalDesktopStyle.current.sizes["radius-lg"]?.dp ?: 26.dp
            val area = when (placement) {
                DetailPlacement.Fold -> Modifier.size(0.dp)
                DetailPlacement.Split -> Modifier.align(Alignment.CenterEnd).fillMaxHeight().layout { measurable, constraints ->
                    val remaining = (constraints.maxWidth - 1.dp.roundToPx()).coerceAtLeast(0)
                    val width = remaining - (remaining / 2.2f).roundToInt()
                    val child = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                    layout(width, child.height) { child.place(0, 0) }
                }
                DetailPlacement.Drawer -> Modifier.align(Alignment.CenterEnd).fillMaxHeight().layout { measurable, constraints ->
                    val width = detailDrawerWidth(constraints.maxWidth.toDp()).roundToPx()
                    val child = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                    layout(width, child.height) { child.place(0, 0) }
                }.onSizeChanged { extent = it.width }.graphicsLayer {
                    translationX = direction * size.width * (1f - panel.progress)
                }
                else -> Modifier.fillMaxSize()
            }
            val host = area.inactivePlayer(!enabled).then(if (folded) Modifier else Modifier.semantics { paneTitle = "详情" })
                .focusRequester(first).onFocusChanged { focused = it.hasFocus }.focusGroup()
            Surface(host, shape = if (drawer) RoundedCornerShape(topStart = corner, bottomStart = corner) else RectangleShape,
                color = if (drawer) colors.surface.copy(alpha = 1f) else Color.Transparent) {
                CompositionLocalProvider(LocalSelectionBackEnabled provides (enabled && LocalSelectionBackEnabled.current),
                    LocalPlayerMotion provides (if (drawer) enabled && motion else LocalPlayerMotion.current)) {
                    Column {
                        if (drawer) key(owner) { QueueGrip(true, direction, extent, panel, motion, enabled, close) }
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            if (!folded) details(if (drawer) close else back)
                        }
                    }
                }
            }
        }
    }
}
