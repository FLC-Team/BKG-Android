package cn.flc.bk

import android.os.Build
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.Track
import cn.flc.bk.player.playerButtonKeys
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job

internal class MenuAction(
    val label: String, val icon: ImageVector, val enabled: Boolean = true,
    val checked: Boolean? = null, val destructive: Boolean = false, val run: () -> Unit
)

/** A dismissal takes effect before its animation. A retained accessibility callback or
 * a second finger cannot execute a command from a closing or already replaced window.
 */
private class SheetSession {
    var closed by mutableStateOf(false)
        private set

    fun take(): Boolean {
        if (closed) return false
        closed = true
        return true
    }
}

private val LocalSheet = staticCompositionLocalOf<SheetSession> { error("Menu item outside ActionSheet") }

internal const val SHEET_DIM = .36f

/** Keep the gradient stationary across both the grip and the scrolling content.
 * A translucent wallpaper panel must not reduce the drawer's background contrast.
 */
@Composable
internal fun Modifier.sheetBackground(): Modifier {
    val c = MaterialTheme.colorScheme
    val gradient = remember(c.surfaceContainer, c.primary, c.onSurface) {
        val dark = c.surfaceContainer.luminance() < .45f
        val base = lerp(c.surfaceContainer.copy(alpha = 1f), c.primary, if (dark) .075f else .045f)
        val top = lerp(base, c.onSurface, if (dark) .12f else .04f)
        Brush.verticalGradient(listOf(top.copy(.985f), base))
    }
    return background(gradient)
}

@Composable
private fun shortSheet(): Boolean {
    val pane = LocalDialogPane.current
    val height = if (pane == null) LocalConfiguration.current.screenHeightDp.dp
        else with(LocalDensity.current) { pane.area.height.toDp() }
    return height < 450.dp
}

/** System bars are already padded inside the sheet. Otherwise the floating window can
 * be offset below the status bar while still measuring the full display height.
 */
@Composable
private fun SheetWindow(folded: Boolean, opacity: () -> Float) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    val read by rememberUpdatedState(opacity)
    LaunchedEffect(window) {
        snapshotFlow { read().coerceIn(0f, 1f) }.collect { window.setDimAmount(SHEET_DIM * it) }
    }
    DisposableEffect(window, folded) {
        window.setDimAmount(SHEET_DIM)
        if (Build.VERSION.SDK_INT >= 30 && !folded) {
            val attributes = window.attributes
            val previous = attributes.fitInsetsTypes
            val cutout = attributes.layoutInDisplayCutoutMode
            attributes.fitInsetsTypes = 0
            attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            window.attributes = attributes
            onDispose {
                window.attributes = window.attributes.apply {
                    fitInsetsTypes = previous
                    layoutInDisplayCutoutMode = cutout
                }
            }
        } else onDispose { }
    }
}

/** A separate, focusable window keeps player shortcuts and list gestures behind the menu.
 * The grip and content share the same pull, after any inner scrolling is exhausted.
 */
@Composable
internal fun ActionSheet(
    title: String, dismiss: () -> Unit, song: Track? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val pane = LocalDialogPane.current
    val duration = if (LocalWindowMotion.current && LocalPlayerMotion.current)
        LocalDesktopStyle.current.transitionMs ?: 235 else 0
    val close by rememberUpdatedState(dismiss)
    val scope = rememberCoroutineScope()
    val slide = remember { Animatable(if (duration > 0) 1f else 0f) }
    val session = remember { SheetSession() }
    DisposableEffect(session) { onDispose { session.take() } }
    val cancel: () -> Unit = {
        if (session.take()) {
            if (duration == 0) close() else scope.launch {
                slide.animateTo(1f, tween(165))
                close()
            }
        }
    }
    LaunchedEffect(duration) {
        if (!session.closed) slide.animateTo(0f, tween(duration))
    }
    val fitWindow = pane != null || Build.VERSION.SDK_INT < 30
    PaneDialog(cancel, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = fitWindow)) {
        val c = MaterialTheme.colorScheme
        val safe = if (fitWindow) WindowInsets(0) else WindowInsets.safeDrawing
        val short = shortSheet()
        var drag by remember { mutableFloatStateOf(0f) }
        var extent by remember { mutableIntStateOf(1) }
        var springBack by remember { mutableStateOf<Job?>(null) }
        SheetWindow(pane != null) { 1f - slide.value - drag / extent }
        val focus = remember { FocusRequester() }
        LaunchedEffect(focus) { focus.requestFocus() }
        Box(Modifier.fillMaxSize().onPreviewKeyEvent {
            if (it.key != Key.Escape) false else {
                if (it.type == KeyEventType.KeyUp && !it.nativeKeyEvent.isCanceled) cancel()
                true
            }
        }.focusRequester(focus).focusTarget(), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { cancel() } })
            val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
            Surface(modifier = Modifier.windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                .padding(top = 12.dp).widthIn(max = 560.dp).fillMaxWidth()
                .onSizeChanged { extent = it.height.coerceAtLeast(1) }
                .graphicsLayer { translationY = size.height * slide.value + drag }
                .pullDismiss(!session.closed, moved = {
                    springBack?.cancel()
                    if (duration > 0) drag = it
                }, release = { done ->
                    if (done) cancel()
                    else if (duration == 0) drag = 0f
                    else springBack = scope.launch { animate(drag, 0f, animationSpec = tween(155)) { v, _ -> drag = v } }
                })
                .semantics { paneTitle = title; dismiss { cancel(); true } },
                shape = shape, color = Color.Transparent, contentColor = c.onSurface) {
                Column(Modifier.sheetBackground()
                    .windowInsetsPadding(safe.only(WindowInsetsSides.Bottom))) {
                    Box(Modifier.fillMaxWidth().height(30.dp)
                        .scrollable(rememberScrollableState { 0f }, Orientation.Vertical,
                            enabled = !session.closed), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(40.dp, 4.dp).background(c.onSurface.copy(.34f), CircleShape))
                    }
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, bottom = if (short) 10.dp else 20.dp),
                        verticalArrangement = Arrangement.spacedBy(if (short) 8.dp else 14.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (song != null) {
                                Cover(song, Modifier.size(50.dp))
                                Spacer(Modifier.width(12.dp))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(song?.title?.ifBlank { null } ?: title, Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (song != null) {
                                    val byline = listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · ")
                                    Text(byline.ifBlank { title }, color = c.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            IconButton(cancel, Modifier.playerButtonKeys(!session.closed, cancel)) {
                                Box(Modifier.size(30.dp).background(c.onSurface.copy(.075f), CircleShape),
                                    contentAlignment = Alignment.Center) {
                                    PageIcon(Icons.Default.Close, "关闭菜单")
                                }
                            }
                        }
                        CompositionLocalProvider(LocalSheet provides session) { content() }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MenuSection(title: String) {
    Text(title, Modifier.padding(start = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall)
}

@Composable
internal fun MenuCard(content: @Composable ColumnScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    Column(Modifier.fillMaxWidth().clip(shape)
        .background(if (c.surfaceContainer.luminance() < .45f) Color.White.copy(.075f) else Color.White.copy(.78f))
        .border(1.dp, c.onSurface.copy(.045f), shape).padding(5.dp), content = content)
}

@Composable
private fun Modifier.menuAction(item: MenuAction): Modifier {
    val session = LocalSheet.current
    val view = LocalView.current
    val enabled = item.enabled && !session.closed
    val activate: () -> Unit = {
        if (item.enabled && view.hasWindowFocus() && session.take()) item.run()
    }
    return semantics { item.checked?.let { selected = it } }
        .playerButtonKeys(enabled, activate)
        .clickable(enabled = enabled, role = Role.Button, onClick = activate)
}

/** Keep the theme's error hue legible on a tinted card, including light theme reds. */
private fun ColorScheme.menuInk(item: MenuAction): Color {
    if (!item.enabled) return onSurface.copy(.42f)
    if (!item.destructive) return onSurface
    val card = if (surfaceContainer.luminance() < .45f) lerp(surfaceContainer, Color.White, .2f) else Color.White
    for (step in 0..10) {
        val ink = lerp(error, onSurface, step / 10f)
        if (contrast(ink.toArgb(), card.toArgb()) >= 4.5) return ink
    }
    return onSurface
}

/** Balance the last row and give large fonts fewer columns. All commands stay composed,
 * including those outside the viewport, for keyboard and accessibility navigation.
 */
@Composable
internal fun MenuGrid(items: List<MenuAction>) {
    if (items.isEmpty()) return
    MenuCard {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val short = shortSheet()
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val limit = (maxWidth / (72.dp * scale)).toInt().coerceIn(1, 4)
            val rows = (items.size + limit - 1) / limit
            val columns = (items.size + rows - 1) / rows
            val cellWidth = maxWidth / columns
            Column(Modifier.fillMaxWidth()) {
                items.chunked(columns).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        for (item in row) key(item.label) {
                            val c = MaterialTheme.colorScheme
                            val active = item.checked == true
                            val ink = c.menuInk(item)
                            Column(Modifier.width(cellWidth).clip(RoundedCornerShape(14.dp))
                                .menuAction(item).padding(vertical = if (short) 6.dp else 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.size(if (short) 40.dp else 48.dp)
                                    .background(if (active) c.primary else ink.copy(.08f), CircleShape),
                                    contentAlignment = Alignment.Center) {
                                    Icon(item.icon, null, Modifier.size(23.dp), tint = if (active) c.onPrimary else ink)
                                }
                                Spacer(Modifier.height(if (short) 4.dp else 7.dp))
                                Text(item.label, color = ink, textAlign = TextAlign.Center,
                                    fontSize = 12.sp, lineHeight = 17.sp,
                                    fontWeight = if (active) FontWeight.Medium else FontWeight.Normal)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Long labels, availability notes and destructive actions get a full-width target. */
@Composable
internal fun MenuRow(
    item: MenuAction, leading: (@Composable () -> Unit)? = null, detail: (@Composable () -> Unit)? = null
) = key(item.label) {
    val c = MaterialTheme.colorScheme
    val ink = c.menuInk(item)
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp))
        .background(if (item.checked == true) c.primary.copy(.09f) else Color.Transparent)
        .menuAction(item).heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (leading == null) Icon(item.icon, null, Modifier.size(21.dp), tint = ink) else leading()
        Column(Modifier.weight(1f)) {
            Text(item.label, style = MaterialTheme.typography.bodyMedium, color = ink)
            detail?.invoke()
        }
        if (item.checked == true) PageIcon(Icons.Default.Check, null, tint = ink)
    }
}
