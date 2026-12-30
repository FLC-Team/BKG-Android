package cn.flc.bk

import android.view.KeyEvent
import android.view.ViewTreeObserver
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import cn.flc.bk.player.LocalPlayerMotion

/** Distances are from the logical start of the row in both layout directions. Preserve
 * a manual offset if the tab is already visible and never scroll the enclosing song list.
 */
internal fun tabOffset(widths: List<Int>, gap: Int, index: Int, viewport: Int, current: Int): Int? {
    if (index !in widths.indices || viewport <= 0 || widths.any { it <= 0 }) return null
    var start = 0
    for (i in 0 until index) start += widths[i] + gap
    val end = start + widths[index]
    val target = when {
        widths[index] >= viewport || start < current -> start
        end > current + viewport -> end - viewport
        else -> current
    }
    return target.coerceIn(0, (widths.sum() + widths.lastIndex * gap - viewport).coerceAtLeast(0))
}

internal enum class TabCommand { Pass, Consume, Activate, Previous, Next, First, Last }

/** Handle activation on an uncancelled release from this exact tab. Moving focus never
 * changes a preference or fires a search. Modified shortcuts and media keys pass through.
 */
internal class TabKeys {
    private var held = -1
    private var origin = 0
    fun reset() { held = -1 }

    fun handle(code: Int, action: Int, modified: Boolean, repeat: Int, cancelled: Boolean, rtl: Boolean,
               device: Int = 0, windowFocused: Boolean = true): TabCommand {
        val command = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (rtl) TabCommand.Next else TabCommand.Previous
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (rtl) TabCommand.Previous else TabCommand.Next
            KeyEvent.KEYCODE_MOVE_HOME -> TabCommand.First
            KeyEvent.KEYCODE_MOVE_END -> TabCommand.Last
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_CENTER -> TabCommand.Activate
            else -> return TabCommand.Pass
        }
        if (!windowFocused) {
            reset()
            return if (command == TabCommand.Activate) TabCommand.Consume else TabCommand.Pass
        }
        if (action == KeyEvent.ACTION_UP && held == code) {
            reset()
            return if (modified || cancelled || device != origin) TabCommand.Consume else command
        }
        if (action == KeyEvent.ACTION_DOWN && repeat == 0) {
            reset()
            origin = device
            if (!modified && !cancelled) held = code
        }
        return if (held == code || !modified && command == TabCommand.Activate) TabCommand.Consume else TabCommand.Pass
    }
}

/** One window listener per strip. A dialog or another window can take focus between
 * key-down and key-up without moving the Compose focus node.
 */
@Composable
internal fun rememberTabKeys(requesters: List<FocusRequester>, selected: Int?, rail: Boolean = false): List<TabKeys> {
    val view = LocalView.current
    val keys = remember(view, requesters, selected, rail) { requesters.map { TabKeys() } }
    DisposableEffect(keys) {
        val observer = view.viewTreeObserver
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (!focused) keys.forEach(TabKeys::reset)
        }
        observer.addOnWindowFocusChangeListener(listener)
        onDispose {
            keys.forEach(TabKeys::reset)
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
        }
    }
    return keys
}

/** Keep the rail's horizontal focus traversal available to the content pane. */
@Composable
internal fun Modifier.tabInput(keys: TabKeys, index: Int, requesters: List<FocusRequester>, choose: (Int) -> Unit,
                               rail: Boolean = false): Modifier {
    val view = LocalView.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        val code = event.keyCode
        if (rail && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT))
            return@onPreviewKeyEvent false
        when (keys.handle(code, event.action, !event.hasNoModifiers(), event.repeatCount,
            event.isCanceled, rtl, event.deviceId, view.hasWindowFocus())) {
            TabCommand.Pass -> return@onPreviewKeyEvent false
            TabCommand.Consume -> Unit
            TabCommand.Activate -> choose(index)
            TabCommand.First -> requesters.first().requestFocus()
            TabCommand.Last -> requesters.last().requestFocus()
            TabCommand.Previous -> requesters[(index + requesters.lastIndex) % requesters.size].requestFocus()
            TabCommand.Next -> requesters[(index + 1) % requesters.size].requestFocus()
        }
        true
    }
}

/** One small, fully measured row so keyboard users can reach even a completely off-screen
 * tab. Only an explicit navigation key requests focus. Recomposition just reveals selection.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Tabs(labels: List<String>, selected: Int, choose: (Int) -> Unit) {
    if (labels.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val style = LocalDesktopStyle.current
    val density = LocalDensity.current
    val gap = style.space("xs", 6)
    val spacing = with(density) { gap.roundToPx() }
    val shape = style.pill(9999)
    val scroll = rememberScrollState()
    val viewport = scroll.viewportSize
    val cap = if (viewport > 0) with(density) { viewport.toDp().coerceAtLeast(48.dp) } else Dp.Infinity
    val sizes = remember(labels) { List(labels.size) { mutableIntStateOf(0) } }
    val requesters = remember(labels) { List(labels.size) { FocusRequester() } }
    val inputs = rememberTabKeys(requesters, selected)
    var focused by remember(labels) { mutableIntStateOf(-1) }
    // A click, accessibility action or external change can select a different tab without
    // moving keyboard focus. Reveal that selection until the user moves focus again.
    var browsing by remember(labels, selected) { mutableStateOf(false) }
    var positioned by remember(labels) { mutableStateOf(false) }
    val widths = sizes.map { it.intValue }
    val target = if (browsing && focused in labels.indices) focused else selected
    val motion = LocalWindowMotion.current && LocalPlayerMotion.current && LocalWindowInfo.current.isWindowFocused
    val duration = style.transitionMs ?: 180
    LaunchedEffect(target, widths, viewport, spacing, motion, duration) {
        val offset = tabOffset(widths, spacing, target, viewport, scroll.value) ?: return@LaunchedEffect
        val animate = positioned && motion && duration > 0
        positioned = true
        if (offset == scroll.value) return@LaunchedEffect
        if (animate) scroll.animateScrollTo(offset, tween(duration)) else scroll.scrollTo(offset)
    }
    Row(Modifier.padding(bottom = style.space("sm", 9)).horizontalScroll(scroll)
        .selectableGroup().focusProperties {
            enter = { requesters.getOrNull(selected) ?: FocusRequester.Default }
        }.focusGroup(), horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
        labels.forEachIndexed { index, label ->
            val active = selected == index
            val tint = if (active) colors.primary else colors.surface
            val ink = if (active) colors.onPrimary else colors.onSurface
            val fill = if (motion && duration > 0) animateColorAsState(tint, tween(duration), label = "标签底色").value else tint
            val foreground = if (motion && duration > 0) animateColorAsState(ink, tween(duration), label = "标签文字").value else ink
            val keys = inputs[index]
            val outline = if (index == focused) Modifier.border(2.dp, colors.onSurface, shape) else Modifier
            Box(Modifier.widthIn(max = cap).sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .onSizeChanged { sizes[index].intValue = it.width }
                .focusRequester(requesters[index]).onFocusChanged {
                    if (it.isFocused) {
                        focused = index
                        browsing = true
                    } else {
                        keys.reset()
                        if (focused == index) focused = -1
                    }
                }.tabInput(keys, index, requesters, choose).clip(shape).then(outline)
                .selectable(active, role = Role.Tab, onClick = { choose(index) }),
                contentAlignment = Alignment.Center) {
                Text(label, Modifier.background(fill, shape).padding(15.dp, 9.dp),
                    color = foreground, fontSize = 14.sp,
                    lineHeight = 20.sp, fontWeight = if (active) FontWeight.Medium else FontWeight.Normal)
            }
        }
    }
}
