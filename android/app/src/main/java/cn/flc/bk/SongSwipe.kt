package cn.flc.bk

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import kotlin.math.abs

internal fun songSwipeThreshold(action: SongSwipeAction, sensitivity: Float, widthDp: Float): Float {
    val distance = when (action) {
        SongSwipeAction.Actions -> 48f
        SongSwipeAction.Queue -> 76f
        SongSwipeAction.Favorite -> 92f
        SongSwipeAction.Disabled -> return Float.POSITIVE_INFINITY
    }
    return (distance * sensitivity).coerceAtMost(widthDp * .42f).coerceAtLeast(40f)
}

/** A direction is locked once per contact. Pulling back can cancel it but cannot
 * dispatch the opposite shortcut. Child buttons and system edges never initiate it.
 */
internal fun horizontalSongSwipe(dx: Float, dy: Float, slop: Float): Boolean =
    abs(dx) > slop && abs(dx) > abs(dy) * 1.6f

/** A horizontal start does not authorize a later vertical release on another song.
 * Limit vertical travel even on an unusually tall row or a wide tablet.
 */
internal fun songSwipeInRow(dx: Float, dy: Float, y: Float, height: Float, limit: Float): Boolean =
    y >= 0f && y < height && abs(dy) <= minOf(height * .6f, limit) && abs(dx) >= abs(dy) * 1.35f

/** Let the artist/album link or its own scrolling container see the drag first. */
@Composable
internal fun Modifier.songCreditGuard(): Modifier {
    val host = LocalSongGestures.current ?: return this
    return pointerInput(host) {
        awaitEachGesture {
            host.creditPress = awaitFirstDown(false, PointerEventPass.Initial).uptimeMillis
        }
    }
}

/** The row keeps its original click, long-click, focus and menu controls. Only an
 * unambiguous horizontal drag takes ownership, and no write happens before release.
 */
@Composable
internal fun SwipeSongRow(
    modifier: Modifier, song: Track, model: BrowseModel, enabled: Boolean,
    current: () -> Boolean, more: () -> Unit, body: Modifier, content: @Composable RowScope.() -> Unit
) {
    val host = LocalSongGestures.current
    val prefs = LocalGesturePreferences.current
    if (host == null || !enabled) {
        Row(modifier.then(body), verticalAlignment = Alignment.CenterVertically, content = content)
        return
    }
    val density = LocalDensity.current
    val pxPerDp = density.density
    val direction = LocalLayoutDirection.current
    val rtl = direction == LayoutDirection.Rtl
    val minLeft = WindowInsets.systemGestures.getLeft(density, direction)
    val minRight = WindowInsets.systemGestures.getRight(density, direction)
    val view = LocalView.current
    val feedback = rememberGestureFeedback()
    val check by rememberUpdatedState(current)
    val openMore by rememberUpdatedState(more)
    val owner = remember(host, song) { Any() }
    val open = host.open?.takeIf { it.owner === owner }
    val favorites = host.favorites
    val heart = favorites?.heart(song, host.localShelf)
    val add = model.usesAccount(song)
    val width = with(density) { (if (add) 144.dp else 96.dp).toPx() }
    var offset by remember(owner) { mutableFloatStateOf(0f) }
    var dragging by remember(owner) { mutableStateOf(false) }
    var released by remember(owner) { mutableIntStateOf(0) }
    var action by remember(owner) { mutableStateOf(SongSwipeAction.Disabled) }
    var armed by remember(owner) { mutableStateOf(false) }
    val side by remember(owner) { derivedStateOf { if (offset > 0f) 1 else if (offset < 0f) -1 else 0 } }
    DisposableEffect(owner) { onDispose { host.close(owner) } }
    // A vertical fling should never launch one no-op settling coroutine per new row.
    if (!dragging && (side != 0 || open != null)) {
        val duration = if (LocalPlayerMotion.current) motionDuration(170) else 0
        LaunchedEffect(owner, open, duration, width, released) {
            val target = (open?.side ?: 0) * width
            if (duration == 0 || offset == target) offset = target
            else animate(offset, target, animationSpec = tween(duration)) { v, _ -> if (!dragging) offset = v }
        }
    }
    fun valid() = view.hasWindowFocus() && check() && model.canEditQueue(song)
    fun favorite() {
        if (heart?.action != null) favorites?.submit(song, host.localShelf, heart)
        else {
            feedback(GestureCue.Error)
            model.notify(heart?.notice ?: "暂时无法更改喜欢状态")
        }
    }
    val input = Modifier.pointerInput(owner, prefs, heart, add, direction, minLeft, minRight) {
        val left = maxOf(minLeft.toFloat(), (if (rtl) 48.dp else 24.dp).toPx())
        val right = maxOf(minRight.toFloat(), (if (rtl) 24.dp else 48.dp).toPx())
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.type != PointerType.Touch || host.open != null || host.position.isScrollInProgress) {
                return@awaitEachGesture
            }
            val credit = host.creditPress == down.uptimeMillis
            val eligible = !credit && !host.selecting && down.position.x >= left && down.position.x <= size.width - right
            val slop = viewConfiguration.touchSlop
            var sign = 0
            var threshold = 0f
            var pulsed = false
            try {
                while (true) {
                    // Resolve movement before the child click recognizers. Unclaimed
                    // vertical or diagonal movement remains available to LazyColumn.
                    val event = awaitPointerEvent(if (credit) PointerEventPass.Main else PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    if (sign == 0) {
                        if (!change.pressed || change.uptimeMillis - down.uptimeMillis >=
                            viewConfiguration.longPressTimeoutMillis) break
                        if (delta.getDistance() < slop) continue
                        if (!horizontalSongSwipe(delta.x, delta.y, slop)) break
                        // A disabled shortcut is still a drag, never a click on the song underneath.
                        change.consume()
                        if (!eligible || !valid()) break
                        sign = if (delta.x > 0f) 1 else -1
                        action = if (sign > 0) prefs.swipeRight else prefs.swipeLeft
                        if (action == SongSwipeAction.Disabled) break
                        threshold = songSwipeThreshold(action, prefs.sensitivity, size.width / pxPerDp) * pxPerDp
                        dragging = true
                    }
                    change.consume()
                    if (!songSwipeInRow(delta.x, delta.y, change.position.y, size.height.toFloat(), 40.dp.toPx())) break
                    val distance = (delta.x * sign).coerceAtLeast(0f)
                    val limit = if (action == SongSwipeAction.Actions) width else threshold + 16.dp.toPx()
                    offset = sign * distance.coerceAtMost(limit)
                    armed = distance >= threshold
                    if (armed && !pulsed) {
                        feedback(GestureCue.Threshold)
                        pulsed = true
                    }
                    if (!change.pressed) {
                        if (event.type == PointerEventType.Release && armed && valid()) {
                            when (action) {
                                SongSwipeAction.Queue -> Playback.swipeNext(song)
                                SongSwipeAction.Actions -> host.open = OpenSongActions(owner, sign)
                                SongSwipeAction.Favorite -> favorite()
                                SongSwipeAction.Disabled -> Unit
                            }
                        }
                        break
                    }
                }
            } finally {
                if (dragging) released++
                dragging = false
                armed = false
            }
        }
    }
    // The body already clips its corners. Keep the gesture node outside the optional
    // layers so crossing zero mid-drag never replaces the pointer owner.
    val mask = if (side == 0) Modifier else Modifier.clip(RoundedCornerShape(14.dp))
    Box(modifier.fillMaxWidth().then(input).then(mask),
        contentAlignment = Alignment.CenterStart) {
        if (side != 0) {
            val start = (side > 0) != rtl
            val align = if (start) Alignment.CenterStart else Alignment.CenterEnd
            val colors = MaterialTheme.colorScheme
            val background = if (armed || open != null) colors.primaryContainer else colors.surfaceVariant
            // Clip to the exposed strip. Artwork and text retain their original transparent surface.
            Box(Modifier.matchParentSize().drawWithContent {
                val strip = abs(offset).coerceAtMost(size.width)
                val x = if (offset > 0f) 0f else size.width - strip
                clipRect(left = x, right = x + strip) { this@drawWithContent.drawContent() }
            }.background(background), contentAlignment = align) {
                if (action == SongSwipeAction.Actions) {
                    fun runAction(block: () -> Unit) {
                        if (host.open !== open || open == null) return
                        host.close(owner)
                        if (valid()) block()
                    }
                    Row(Modifier.pointerInput(open) {
                        awaitEachGesture {
                            val touch = awaitFirstDown(false, PointerEventPass.Initial)
                            open?.inside = touch.uptimeMillis
                        }
                    }) {
                        IconButton({ runAction(::favorite) }, enabled = open != null && heart?.action != null) {
                            PageIcon(if (heart?.checked == true) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                heart?.action?.label ?: "喜欢暂不可用")
                        }
                        if (add) IconButton({ runAction { model.prompt = PlaylistPrompt.Choose(listOf(song)) } },
                            enabled = open != null) { PageIcon(MenuIcons.addPlaylist, "添加到歌单") }
                        IconButton({ runAction(openMore) }, enabled = open != null) {
                            PageIcon(Icons.Default.MoreVert, "更多歌曲操作")
                        }
                    }
                } else {
                    val queue = action == SongSwipeAction.Queue
                    Column(Modifier.width(68.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        PageIcon(if (queue) MenuIcons.next else Icons.Default.Favorite, null)
                        Text(if (queue) "插播" else if (heart?.checked == true) "取消喜欢" else "喜欢",
                            style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            }
        }
        val movement = if (side == 0) Modifier else Modifier.graphicsLayer { translationX = offset }
        Row(movement.then(body),
            verticalAlignment = Alignment.CenterVertically, content = content)
    }
}
