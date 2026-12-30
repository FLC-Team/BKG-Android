package cn.flc.bk.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource

internal val controlEase = CubicBezierEasing(.2f, .7f, .2f, 1f)

@Composable
internal fun Modifier.transportPress(source: InteractionSource, motion: Boolean): Modifier {
    if (!motion) return this
    val down by source.collectIsPressedAsState()
    val scale = animateFloatAsState(if (down) .92f else 1f, tween(100, easing = TrackMotion.fadeEase),
        label = "按下播放控件")
    return graphicsLayer { scaleX = scale.value; scaleY = scaleX }
}

internal data class GlyphPose(val opacity: Float, val scale: Float, val angle: Float)

/** The opacity finishes 40 ms before the rotation. Both use the same progress sample. */
internal fun glyphPose(progress: Float, entering: Boolean): GlyphPose {
    val eased = TrackMotion.enterEase.transform(progress.coerceIn(0f, 1f))
    val fade = TrackMotion.fadeEase.transform((progress * 180f / 140f).coerceIn(0f, 1f))
    val amount = if (entering) 1f - eased else eased
    return GlyphPose(if (entering) fade else 1f - fade, 1f - .35f * amount,
        (if (entering) -12f else 12f) * amount)
}

/** Remember only drawable IDs outside the per-track action key. There is exactly one
 * clickable, focusable and announced action, even on a rapid change of play mode.
 */
@Composable
internal fun rememberTransportIcon(
    asset: Int, animated: Boolean, size: Modifier, tint: Color
): @Composable () -> Unit {
    var previous by remember { mutableIntStateOf(asset) }
    var leaving by remember(asset) { mutableStateOf(previous.takeIf { animated && it != asset }) }
    val progress = remember(asset) { Animatable(if (leaving == null) 1f else 0f) }
    SideEffect { previous = asset }
    LaunchedEffect(progress, animated) {
        if (!animated) progress.snapTo(1f)
        else if (progress.value < 1f) progress.animateTo(1f, tween(180, easing = LinearEasing))
        leaving = null
    }
    fun pose(entering: Boolean) = size.graphicsLayer {
        val frame = glyphPose(progress.value, entering)
        alpha = frame.opacity
        scaleX = frame.scale
        scaleY = frame.scale
        rotationZ = frame.angle
    }
    return {
        val old = leaving?.takeIf { animated }
        Box {
            if (old != null) Icon(painterResource(old), null, pose(false), tint)
            Icon(painterResource(asset), null, if (old == null) size else pose(true), tint)
        }
    }
}
