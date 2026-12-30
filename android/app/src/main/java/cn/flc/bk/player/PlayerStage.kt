package cn.flc.bk.player

import android.animation.ValueAnimator
import androidx.compose.animation.core.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.GestureCue
import cn.flc.bk.LocalGesturePreferences
import cn.flc.bk.LocalWindowMotion
import cn.flc.bk.rememberGestureFeedback
import kotlin.math.roundToInt

/** Both anchors use root coordinates so the tablet rail may disappear during the transition. */
private data class Anchor(val id: String, val bounds: Rect, val hasCover: Boolean)
private class Stage(val expanded: State<Boolean>) : PanelMotion(expanded.value) {
    val lyricReturn = LyricReturn()
    var origin by mutableStateOf<Anchor?>(null)
    var sharedCover by mutableStateOf<String?>(null)
    var viewport by mutableStateOf(IntSize.Zero)
}
private val LocalStage = staticCompositionLocalOf<Stage?> { null }
internal val LocalPlayerReading = compositionLocalOf { false }
internal val LocalPlayerMotion = compositionLocalOf { true }
internal val LocalPlayerActive = compositionLocalOf { true }
internal val LocalPlayerPreview = compositionLocalOf { false }

@Composable
internal fun rememberPlayerMotion(lowPower: Boolean, reading: Boolean): Boolean {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return playerMotionAllowed(LocalWindowMotion.current && ValueAnimator.areAnimatorsEnabled(), lowPower,
        reading, lifecycle == Lifecycle.State.RESUMED)
}

/** Keep the measured capsule and the full-size cover in the same layout, including a reversed exit. */
@Composable
internal fun PlayerStage(
    modifier: Modifier, expanded: Boolean, lowPower: Boolean = false, content: @Composable BoxScope.() -> Unit
) {
    val reading = rememberTouchExploration()
    val allowed = rememberPlayerMotion(lowPower, reading)
    // The player settings preview lives in a separate, focused window and checks its own visibility.
    val motion = allowed && LocalWindowInfo.current.isWindowFocused
    val target = rememberUpdatedState(expanded)
    val stage = remember { Stage(target) }
    val thumbnail = remember { CapsuleArtwork() }
    LaunchedEffect(expanded, motion, stage.revision) {
        stage.settle(expanded, motion, enterMs = 400, exitMs = 400, easing = TrackMotion.enterEase)
    }
    CompositionLocalProvider(LocalStage provides stage, LocalLyricReturn provides stage.lyricReturn,
        LocalCapsuleArtwork provides thumbnail,
        LocalPlayerReading provides reading, LocalPlayerMotion provides allowed) {
        Box(modifier.onSizeChanged { stage.viewport = it }, content = content)
    }
}

/** Keep the underlying layout measured so the capsule remains a return anchor. */
@Composable
internal fun playerCoversBrowser(): Boolean {
    val stage = LocalStage.current ?: return false
    val covered by remember(stage) {
        derivedStateOf { stage.expanded.value && stage.progress >= 1f }
    }
    return covered
}

@Composable
internal fun PlayerBackHandler(enabled: Boolean, close: () -> Unit) {
    val panel = LocalStage.current?.takeIf { LocalPlayerMotion.current && LocalWindowInfo.current.isWindowFocused }
    PlayerReturnHandler(enabled, panel, close)
}

@Composable
internal fun PlayerOverlay(content: @Composable () -> Unit) {
    val stage = LocalStage.current ?: return
    val visible by remember(stage) { derivedStateOf { stage.expanded.value || stage.progress > 0f } }
    if (!visible) return
    val active = stage.expanded.value
    var opened by remember { mutableStateOf(active) }
    SideEffect { if (active) opened = true }
    CompositionLocalProvider(LocalPlayerActive provides active, LocalPlayerPreview provides (!opened && !active)) {
        Box(Modifier.fillMaxSize().inactivePlayer(!active)) { content() }
    }
}

/** Outgoing content cannot be hit, announced or focused while the replacement fades in. */
internal fun Modifier.inactivePlayer(inactive: Boolean): Modifier =
    if (!inactive) this else behindPlayer(true)
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }

/** Keep the pointer surface stationary. A changed song, viewport or visibility cancels the old gesture. */
internal fun Modifier.playerSwipe(
    song: String?, row: Int, pending: String? = null,
    up: (() -> Unit)? = null, down: (() -> Unit)? = null, horizontal: Boolean = true,
    previous: () -> Unit = Playback::previous, next: () -> Unit = Playback::next,
    neighbour: NeighbourSwipe? = null
) = composed {
    val stage = LocalStage.current
    val open = stage?.expanded?.value
    val viewport = stage?.viewport
    val active = LocalPlayerActive.current && !LocalPlayerReading.current && LocalWindowInfo.current.isWindowFocused
    val motion = LocalPlayerMotion.current
    val sensitivity = LocalGesturePreferences.current.sensitivity
    val feedback by rememberUpdatedState(rememberGestureFeedback())
    val onUp by rememberUpdatedState(up)
    val onDown by rememberUpdatedState(down)
    val onPrevious by rememberUpdatedState(previous)
    val onNext by rememberUpdatedState(next)
    val verticalStage = down != null || up != null && horizontal
    var shift by remember { mutableStateOf(Offset.Zero) }
    val offset = animateOffsetAsState(if (motion) shift else Offset.Zero,
        spring(stiffness = 750f), label = "播放器滑动")
    pointerInput(song, row, pending, viewport, open, active, motion, horizontal, verticalStage, neighbour, sensitivity) {
        if (!active) return@pointerInput
        val threshold = 44.dp.toPx() * sensitivity
        val travel = ((viewport?.height ?: size.height) * .55f).coerceIn(144.dp.toPx(), 448.dp.toPx())
        awaitEachGesture {
            val initial = awaitFirstDown(requireUnconsumed = false)
            val gesture = PlayerDrag(viewConfiguration.touchSlop)
            val from = stage?.progress ?: 0f
            var result = 0
            var signalled = false
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val point = event.changes.singleOrNull()
                    if (point == null) {
                        event.changes.forEach { it.consume() }
                        break
                    }
                    if (point.id != initial.id || point.isConsumed) break
                    val delta = point.position - initial.position
                    if (point.changedToUp()) {
                        if (gesture.axis != null) {
                            point.consume()
                            gesture.move(delta.x, delta.y)
                            result = gesture.released(threshold)
                            if (gesture.axis == PlayerAxis.Horizontal && horizontal)
                                neighbour?.drag(delta.x, result != 0)
                        }
                        break
                    }
                    if (!point.pressed) break
                    gesture.move(delta.x, delta.y)
                    when (gesture.axis) {
                        null -> {
                            if (delta.getDistance() > viewConfiguration.touchSlop) point.consume()
                            continue
                        }
                        PlayerAxis.Horizontal -> if (horizontal) {
                            if (neighbour != null) neighbour.drag(delta.x, gesture.released(threshold) != 0)
                            else if (motion) shift = Offset(delta.x * .22f, 0f)
                        }
                        PlayerAxis.Vertical -> if (motion) {
                            if (verticalStage) stage?.move(gesture, gesture.progress(from, travel))
                            else if (up != null) shift = Offset(0f, delta.y.coerceAtMost(0f) * .22f)
                        }
                    }
                    val crossing = gesture.released(threshold)
                    if (!signalled && crossing != 0 && when (gesture.axis) {
                        PlayerAxis.Horizontal -> horizontal
                        PlayerAxis.Vertical -> if (crossing < 0) onUp != null else onDown != null
                        null -> false
                    }) {
                        signalled = true
                        feedback(GestureCue.Threshold)
                    }
                    point.consume()
                }
            } finally {
                shift = Offset.Zero
                stage?.release(gesture)
                if (gesture.axis == PlayerAxis.Horizontal) neighbour?.release(motion, result)
            }
            if (result != 0) when (gesture.axis) {
                PlayerAxis.Horizontal -> if (horizontal) {
                    if (result < 0) onNext() else onPrevious()
                }
                PlayerAxis.Vertical -> if (result < 0) onUp?.invoke() else onDown?.invoke()
                null -> Unit
            }
        }
    }.graphicsLayer {
        translationX = if (motion) offset.value.x else 0f
        translationY = if (motion) offset.value.y else 0f
    }
}

/** Return keyboard navigation to the measured capsule without focusing the app on a touch launch. */
@Composable
internal fun Modifier.capsuleFocus(): Modifier {
    val stage = LocalStage.current ?: return this
    val keyboard = LocalInputModeManager.current
    val focus = remember { FocusRequester() }
    var opened by remember { mutableStateOf(false) }
    val expanded = stage.expanded.value
    LaunchedEffect(expanded) {
        if (opened && !expanded && keyboard.inputMode == InputMode.Keyboard) focus.requestFocus()
        opened = expanded
    }
    return focusRequester(focus)
}

@Composable
internal fun Modifier.capsuleAnchor(song: Track, hasCover: Boolean): Modifier {
    val stage = LocalStage.current ?: return this
    DisposableEffect(stage) { onDispose { stage.origin = null } }
    SideEffect {
        val anchor = stage.origin
        if (anchor != null && (song.id != anchor.id || hasCover != anchor.hasCover)) {
            stage.origin = Anchor(song.id, anchor.bounds, hasCover)
        }
    }
    return onGloballyPositioned { coordinates ->
        if (!stage.expanded.value && coordinates.isAttached) {
            val rect = coordinates.boundsInRoot()
            if (!rect.isEmpty) stage.origin = Anchor(song.id, rect, hasCover)
        }
    }.graphicsLayer {
        // In phone lyric view there is no large cover to take over the miniature.
        alpha = if (hasCover && stage.sharedCover == song.id && stage.progress > 0f) 0f else 1f - stage.progress
    }
}

/** Interpolate the already measured texture in one graphics layer, without resizing its image request. */
@Composable
internal fun ExpandingCover(
    modifier: Modifier,
    song: Track,
    tint: Color,
    hasCover: Boolean,
    content: @Composable (Modifier) -> Unit
) {
    val stage = LocalStage.current
    var destination by remember { mutableStateOf<Rect?>(null) }
    val useImage = remember(song.id, stage?.expanded?.value, stage?.revision) {
        hasCover || stage?.origin?.takeIf { it.id == song.id }?.hasCover == true
    }
    val route = remember(song.id, useImage) { CoverRoute() }
    DisposableEffect(stage, song.id, useImage) {
        if (useImage) stage?.sharedCover = song.id
        onDispose { if (stage != null && useImage && stage.sharedCover == song.id) stage.sharedCover = null }
    }
    Box(modifier.onGloballyPositioned { if (it.isAttached) destination = it.boundsInRoot() }) {
        content(Modifier.fillMaxSize().graphicsLayer {
            val amount = stage?.progress ?: 1f
            val from = stage?.origin?.takeIf { useImage && it.id == song.id }?.bounds
            val to = destination
            val scale = if (stage != null && from != null && to != null && !to.isEmpty) {
                val frame = route.frame(from, to, amount, stage.expanded.value)
                translationX = frame.center.x - to.center.x
                translationY = frame.center.y - to.center.y
                frame.width / to.width
            } else {
                alpha = amount
                0.94f + .06f * amount
            }
            scaleX = scale
            scaleY = scaleX
            shape = RoundedCornerShape((50 - amount * 36).roundToInt())
            ambientShadowColor = tint
            spotShadowColor = tint
            shadowElevation = amount * 28.dp.toPx()
            clip = true
        })
    }
}

/** All non-cover layers travel one viewport together. The measured cover has a
 * separate route from the capsule, so it must not inherit a second translation.
 */
@Composable
internal fun Modifier.playerReveal(): Modifier {
    val stage = LocalStage.current ?: return this
    return graphicsLayer {
        translationY = (1f - stage.progress) * stage.viewport.height
    }
}
