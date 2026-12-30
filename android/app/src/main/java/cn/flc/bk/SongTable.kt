package cn.flc.bk

import android.view.KeyEvent
import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.behindPlayer
import kotlinx.coroutines.launch

/** Bound to this shelf's filtered occurrences, not to a title or a recording shared by multiple rows. */
internal class SongListNavigation(occurrence: Int, val key: String?) {
    val index = if (occurrence >= 0 && key != null) occurrence + 2 else -1
    val header = FocusRequester()
    val current = FocusRequester()
}

@Composable
internal fun Modifier.songJumpAnchor(requester: FocusRequester): Modifier {
    var focused by remember(requester) { mutableStateOf(false) }
    val ring = if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(14.dp))
        else Modifier
    return focusRequester(requester).onFocusChanged { focused = it.isFocused }.then(ring)
}

/** Lazy offsets are relative to the start of the content padding. An exceptionally tall
 * row should start at the visible edge instead of hiding its first line above the viewport.
 */
internal fun songCenterOffset(start: Int, end: Int, height: Int): Int =
    -start - (end - start - height).coerceAtLeast(0) / 2

internal val LocalSongTop = compositionLocalOf<(() -> Unit)?> { null }

/** Keep the scroll alive when the compact title leaves composition, but cancel it
 * when switching shelves. Each pane owns its list and its keyboard focus target.
 */
@Composable
internal fun rememberSongTop(position: LazyListState, header: FocusRequester? = null): () -> Unit {
    val window = LocalWindowInfo.current
    val input = LocalInputModeManager.current
    val focus = LocalFocusManager.current
    val motion = LocalPlayerMotion.current && motionDuration(300) > 0
    val scope = key(position) { rememberCoroutineScope() }
    val currentHeader by rememberUpdatedState(header)
    return {
        scope.launch {
            if (!window.isWindowFocused || !position.canScrollBackward && !position.isScrollInProgress) return@launch
            val keyboard = input.inputMode == InputMode.Keyboard
            if (!keyboard) focus.clearFocus()
            position.scrollSongsTo(0, motion)
            if (keyboard && currentHeader != null) {
                withFrameNanos { }
                if (window.isWindowFocused && input.inputMode == InputMode.Keyboard &&
                    !position.isScrollInProgress && position.layoutInfo.visibleItemsInfo.any { it.index == 0 })
                    currentHeader?.requestFocus()
            }
        }
    }
}

/** Only double taps scroll. A screen reader or keyboard can activate the same
 * action directly, without having to reproduce a timed touch gesture.
 */
@Composable
internal fun Modifier.songTopTitle(top: (() -> Unit)? = LocalSongTop.current): Modifier {
    if (top == null) return this
    val window = LocalWindowInfo.current
    val keys = remember(top, window.isWindowFocused) { TabKeys() }
    return pointerInput(top) { detectTapGestures(onDoubleTap = { top() }) }
        .semantics { onClick("回到顶部") { top(); true } }
        .onFocusChanged { if (!it.isFocused) keys.reset() }
        .onPreviewKeyEvent {
            val event = it.nativeKeyEvent
            when (event.keyCode) {
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_SPACE -> Unit
                else -> return@onPreviewKeyEvent false
            }
            when (keys.handle(event.keyCode, event.action, !event.hasNoModifiers(), event.repeatCount,
                event.isCanceled, false, event.deviceId, window.isWindowFocused)) {
                TabCommand.Activate -> { top(); true }
                TabCommand.Consume -> true
                else -> false
            }
        }.focusable()
}

/** Compose skips the middle of very long lists while keeping the approach animated. */
internal suspend fun LazyListState.scrollSongsTo(index: Int, motion: Boolean, offset: Int = 0) {
    if (motion) animateScrollToItem(index, offset) else scrollToItem(index, offset)
}

private class SongJump(val byKeyboard: Boolean)

/** Estimate from visible rows, then correct the centre using the actual occurrence. */
private suspend fun LazyListState.revealSong(target: SongListNavigation, motion: Boolean) {
    val index = target.index
    val info = layoutInfo
    if (index !in 0 until info.totalItemsCount) return
    val estimate = info.visibleItemsInfo.firstOrNull { it.index == index }?.size
        ?: info.visibleItemsInfo.firstOrNull { it.index >= 2 }?.size ?: 0
    val offset = songCenterOffset(info.viewportStartOffset, info.viewportEndOffset, estimate)
    scrollSongsTo(index, motion, offset)
    val measured = layoutInfo
    val row = measured.visibleItemsInfo.firstOrNull { it.index == index && it.key == target.key } ?: return
    val exact = songCenterOffset(measured.viewportStartOffset, measured.viewportEndOffset, row.size)
    if (exact != offset) scrollSongsTo(index, motion, exact)
}

/** Remove the action as soon as the song disappears, even during the exit fade. */
@Composable
private fun LocateSongButton(
    visible: Boolean, duration: Int, modifier: Modifier, action: (Boolean) -> Unit
) {
    val input = LocalInputModeManager.current
    val enter = if (duration == 0) EnterTransition.None else
        fadeIn(tween(duration)) + scaleIn(tween(duration), initialScale = .78f) +
            slideInVertically(tween(duration)) { it / 5 }
    val exit = if (duration == 0) ExitTransition.None else
        fadeOut(tween(duration)) + scaleOut(tween(duration), targetScale = .84f)
    AnimatedVisibility(visible, modifier, enter = enter, exit = exit) {
        var focused by remember { mutableStateOf(false) }
        SmallFloatingActionButton({ if (visible) action(focused && input.inputMode == InputMode.Keyboard) },
            modifier = Modifier.size(48.dp).behindPlayer(!visible).onFocusChanged { focused = it.isFocused },
            shape = CircleShape) {
            PageIcon(painterResource(R.drawable.bk_locate), "定位当前歌曲")
        }
    }
}

/** Allocate the number column from the unfiltered count. Preserve title space on short
 * panes or large font scales. Avoid measuring the entire list to align visible rows.
 */
@Composable
internal fun SongTable(
    position: LazyListState, total: Int, navigation: SongListNavigation, content: LazyListScope.(Dp, Boolean, Boolean) -> Unit
) {
    val window = LocalWindowInfo.current
    val manager = LocalFocusManager.current
    val input = LocalInputModeManager.current
    val active = LocalSelectionBackEnabled.current
    val buttonDuration = if (active && LocalPlayerMotion.current) motionDuration(180) else 0
    val motion = buttonDuration > 0
    var jump by remember(navigation, active) { mutableStateOf<SongJump?>(null) }
    LaunchedEffect(navigation, active, jump) {
        val request = jump ?: return@LaunchedEffect
        if (!window.isWindowFocused) return@LaunchedEffect
        if (!request.byKeyboard) manager.clearFocus()
        position.revealSong(navigation, motion)
        if (!request.byKeyboard) return@LaunchedEffect
        withFrameNanos { }
        if (!window.isWindowFocused || input.inputMode != InputMode.Keyboard || position.isScrollInProgress) return@LaunchedEffect
        val visible = position.layoutInfo.visibleItemsInfo
        if (visible.any { it.index == navigation.index && it.key == navigation.key }) navigation.current.requestFocus()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val canScroll by remember(position) { derivedStateOf {
            position.canScrollForward || position.canScrollBackward
        } }
        val showCurrent = navigation.index >= 0 && canScroll
        val margin = if (maxWidth < 380.dp) 8.dp else 20.dp
        val available = maxWidth - margin * 2
        val digits = total.toString().length.coerceAtLeast(2)
        val gutter = (digits * 8f * scale + 8f).dp
        val numberWidth = if (available >= 170.dp + 74.dp * scale + gutter) gutter else 0.dp
        val duration = available >= 380.dp + 130.dp * scale
        // Tablet drawers can fit two touch targets long before they can also fit a duration.
        val credits = available >= 260.dp + 100.dp * scale + gutter
        RevealColumn(Modifier.fillMaxSize(), position, contentPadding = PaddingValues(margin, 12.dp)) {
            content(numberWidth, duration, credits)
        }
        // At the end only the overlay moves. Leave the last menu and, on wide
        // panes, the adjacent favourite action reachable without a blank footer.
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val atEnd = showCurrent && !position.canScrollForward && !rtl
        val target = if (atEnd) margin + (if (duration) 96.dp else 48.dp) else 0.dp
        val shift = if (motion) animateDpAsState(target, tween(buttonDuration), label = "避让末行菜单") else null
        val corner = Modifier.align(AbsoluteAlignment.BottomRight).absolutePadding(right = 8.dp, bottom = 8.dp)
            .absoluteOffset { IntOffset(-(shift?.value ?: target).roundToPx(), 0) }
        LocateSongButton(showCurrent, buttonDuration, corner) { jump = SongJump(it) }
    }
}

@Composable
internal fun SongNumber(number: Int, width: Dp, active: Boolean) {
    if (number <= 0) return
    val palette = MaterialTheme.colorScheme
    Text(if (width > 0.dp) number.toString() else "",
        Modifier.width(width).padding(end = if (width > 0.dp) 8.dp else 0.dp)
            .clearAndSetSemantics { contentDescription = if (active) "当前曲目，第 $number 首" else "第 $number 首" },
        color = if (active) palette.primary else palette.onSurfaceVariant,
        fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, textAlign = TextAlign.End,
        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal)
}

@Composable
internal fun SongDuration(duration: Long) {
    val seconds = duration / 1000L
    val text = if (seconds <= 0) "—" else "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    Text(text, Modifier.widthIn(max = 104.dp).padding(horizontal = 10.dp), maxLines = 1,
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp)
}

/** Choose a specific direction without cycling through unrelated sorts. */
@Composable
internal fun OrderMenu(order: SongOrdering, compact: Boolean, choose: (SongOrder) -> Unit) {
    var open by remember(order) { mutableStateOf(false) }
    Box {
        if (compact) {
            IconButton({ open = true }) {
                PageIcon(ActionIcons.list, "选择排序，当前${order.value.label}")
            }
        } else TextButton({ open = true }, Modifier.heightIn(min = 48.dp)) {
            Text(order.value.label, maxLines = 1)
            PageIcon(Icons.Default.KeyboardArrowDown, "选择排序", Modifier.padding(start = 4.dp))
        }
        if (open) ActionSheet("歌曲排序", { open = false }) {
            MenuGrid(SongOrder.entries.map { option ->
                val icon = when (option) {
                    SongOrder.Original -> ActionIcons.list
                    SongOrder.Ascending -> MenuIcons.sortUp
                    SongOrder.Descending -> MenuIcons.sortDown
                    SongOrder.Title -> MenuIcons.music
                    SongOrder.Artist -> MenuIcons.artist
                }
                MenuAction(option.label, icon, checked = option == order.value) {
                    open = false
                    choose(option)
                }
            })
        }
    }
}
