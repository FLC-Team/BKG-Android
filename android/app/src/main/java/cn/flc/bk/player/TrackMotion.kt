package cn.flc.bk.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideIn
import androidx.compose.animation.slideOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import cn.flc.bk.Catalog
import cn.flc.bk.lyrics.FullLyrics
import cn.flc.bk.lyrics.LyricSettingsRevision
import cn.flc.bk.recordingId

/** Distances are in dp, independent of the width of the title or the size of the cover. */
internal data class TrackPose(val x: Int = 0, val y: Int = 0, val scale: Float = 1f) {
    fun offset(density: Density) = with(density) { IntOffset(x.dp.roundToPx(), y.dp.roundToPx()) }
}

/** LyricView uses a shorter, accelerating exit. MusicPlayer moves both layers with the
 * same curve and crossfades an automatic change in place. Opacity uses CSS ease in both.
 */
internal class TrackMotion(change: TrackChange, capsule: Boolean) {
    val enterMs = if (capsule && change != TrackChange.AUTO) 180 else 220
    val exitMs = if (capsule) enterMs else 160
    val exitEase = if (capsule) enterEase else leaveEase
    val enter: TrackPose
    val exit: TrackPose

    init {
        val horizontal = if (capsule) 12 else 20
        when (change) {
            TrackChange.NEXT, TrackChange.PREVIOUS -> {
                val x = if (change == TrackChange.NEXT) horizontal else -horizontal
                enter = TrackPose(x)
                exit = TrackPose(-x)
            }
            TrackChange.SELECT -> {
                enter = TrackPose(y = if (capsule) 12 else 16)
                exit = TrackPose(y = if (capsule) -10 else -12)
            }
            TrackChange.AUTO -> {
                enter = TrackPose(y = if (capsule) 0 else 10)
                exit = TrackPose(y = if (capsule) 0 else -8)
            }
            TrackChange.SHUFFLE -> {
                enter = TrackPose(scale = .96f)
                exit = TrackPose(scale = 1.02f)
            }
        }
    }

    companion object {
        val enterEase = CubicBezierEasing(.22f, 1f, .36f, 1f)
        private val leaveEase = CubicBezierEasing(.4f, 0f, 1f, 1f)
        val fadeEase = CubicBezierEasing(.25f, .1f, .25f, 1f)
    }
}

/** A repeated playlist occurrence may have its own row ID but the same recording.
 * Keep the old layer strictly visual. Progress, transport and gestures stay outside it.
 */
@Composable
internal fun TrackLayer(
    track: Track, change: TrackChange, animated: Boolean, modifier: Modifier = Modifier,
    capsule: Boolean = false, alignment: Alignment = Alignment.TopStart, label: String,
    delayEntrance: Boolean = false,
    content: @Composable (Track) -> Unit
) {
    val density = LocalDensity.current
    val transition = remember(change, capsule, density, animated, delayEntrance) {
        if (!animated) return@remember EnterTransition.None togetherWith ExitTransition.None
        val motion = TrackMotion(change, capsule)
        val start = motion.enter.offset(density)
        val end = motion.exit.offset(density)
        val enter = when {
            start != IntOffset.Zero -> slideIn(tween(motion.enterMs, easing = TrackMotion.enterEase)) { start }
            motion.enter.scale != 1f -> scaleIn(tween(motion.enterMs, easing = TrackMotion.enterEase),
                initialScale = motion.enter.scale)
            else -> EnterTransition.None
        }
        val exit = when {
            end != IntOffset.Zero -> slideOut(tween(motion.exitMs, easing = motion.exitEase)) { end }
            motion.exit.scale != 1f -> scaleOut(tween(motion.exitMs, easing = motion.exitEase),
                targetScale = motion.exit.scale)
            else -> ExitTransition.None
        }
        val incoming = if (delayEntrance) EnterTransition.None
            else enter + fadeIn(tween(motion.enterMs, easing = TrackMotion.fadeEase))
        incoming togetherWith (exit + fadeOut(tween(motion.exitMs, easing = TrackMotion.fadeEase)))
    }
    AnimatedContent(track, modifier.clipToBounds(), contentKey = { it.recordingId },
        transitionSpec = { transition using null }, contentAlignment = alignment, label = label) {
        content(it)
    }
}

/** Freeze the live pane for its 160 ms exit, never the input handlers or the decoder.
 * An account, source, filter or permission change revokes that last frame. The new
 * recording gets its own delayed entrance once verification succeeds.
 */
@Composable
internal fun LyricTrackLayer(
    track: Track, page: FullLyrics, sourceRevision: Int, change: TrackChange,
    animated: Boolean, modifier: Modifier, content: @Composable (FullLyrics, Boolean) -> Unit
) {
    val owner by Catalog.active.collectAsState()
    val style by LyricSettingsRevision.collectAsState()
    val active = LocalPlayerActive.current
    val recording = track.recordingId
    key(owner, sourceRevision) {
        TrackLayer(track, change, animated, modifier, label = "切换歌词", delayEntrance = true) { shown ->
            val current = shown.recordingId == recording
            var prior by remember { mutableStateOf<FullLyrics?>(null) }
            var revision by remember { mutableIntStateOf(-1) }
            // Read observable verification state during composition. The previous observer
            // is deliberately closed before its exit is rendered.
            val eligible = current && active && animated && page.canFade(style)
            if (current) SideEffect {
                prior = page.takeIf { eligible }
                revision = style
            }
            val source = if (current) page else prior?.takeIf {
                active && animated && revision == style && owner?.isCurrentSession() == true &&
                    Catalog.lyricRevision.value == sourceRevision && LyricSettingsRevision.value == style
            }
            if (source != null) CompositionLocalProvider(LocalPlayerActive provides (active && current)) {
                content(source, !current)
            }
        }
    }
}

/** Keep the arrival outside the lyric loader. Only the first verified display for this
 * recording consumes it. Rechecking permissions, changing versions and toggling filters
 * can recreate the ready branch without replaying a stale direction.
 */
@Composable
internal fun rememberLyricEntrance(
    track: Track, change: TrackChange, animated: Boolean
): @Composable (Modifier) -> Modifier {
    val id = track.recordingId
    val previous = remember { mutableStateOf(id) }
    val pending = remember(id) { mutableStateOf(change.takeIf { previous.value != id }) }
    SideEffect { previous.value = id }
    return { modifier ->
        val entry = remember(pending) { pending.value }
        SideEffect { pending.value = null }
        modifier.lyricEntrance(entry, animated)
    }
}

/** Use a single frame clock for the incoming lyric layer. The independent exit cannot delay it. */
@Composable
internal fun Modifier.lyricEntrance(change: TrackChange?, animated: Boolean): Modifier {
    if (change == null) return this
    val motion = remember(change) { TrackMotion(change, capsule = false) }
    val reveal = remember(change) { Animatable(if (animated) 0f else 1f) }
    LaunchedEffect(reveal, animated) {
        if (!animated) reveal.snapTo(1f)
        else if (reveal.value < 1f) reveal.animateTo(1f, tween(motion.enterMs, easing = LinearEasing))
    }
    return graphicsLayer {
        val fraction = if (animated) reveal.value else 1f
        val remaining = 1f - TrackMotion.enterEase.transform(fraction)
        alpha = TrackMotion.fadeEase.transform(fraction)
        translationX = motion.enter.x.dp.toPx() * remaining
        translationY = motion.enter.y.dp.toPx() * remaining
        scaleX = 1f + (motion.enter.scale - 1f) * remaining
        scaleY = scaleX
    }
}
