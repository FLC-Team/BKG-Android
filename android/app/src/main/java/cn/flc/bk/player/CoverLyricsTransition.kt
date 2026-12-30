package cn.flc.bk.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt

/** Both directions sample the same curve. Leave the title, timeline and touch targets stationary. */
internal fun Float.revealBetween(start: Float, end: Float): Float {
    val t = ((this - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** Limit the erase buffer to the centred artwork plus room for its shadow.
 * Keep the measured square and capsule flight unchanged, including in short windows. */
@Composable
internal fun Modifier.coverSquare(side: Dp, constraints: Constraints): Modifier {
    if (this == Modifier) return size(side)
    return with(LocalDensity.current) {
        // Split the actual spare pixels. Rounding both margins up can resize the
        // image by one pixel and restart its decode at each end of the wash.
        fun margin(available: Int) = ((available - side.roundToPx()) / 2).coerceAtLeast(0).toDp().coerceAtMost(28.dp)
        padding(margin(constraints.maxWidth), margin(constraints.maxHeight)).size(side)
    }
}

/** One reversible clock drives both layers. Only the destination receives gestures and
 * accessibility actions. Release the outgoing subtree as soon as the transition settles.
 */
@Composable
internal fun CoverLyricsTransition(
    lyrics: Boolean, animated: Boolean, modifier: Modifier,
    cover: @Composable (panel: Modifier, wash: Modifier) -> Unit, words: @Composable (Modifier) -> Unit
) {
    val target = if (lyrics) 1f else 0f
    val depth = remember(animated, lyrics && !animated) { Animatable(target) }
    var paper by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(animated) {
        if (animated && paper == null) paper = loadInkTexture()
    }
    LaunchedEffect(depth, target, paper) {
        val duration = if (animated) (600 * abs(depth.value - target)).roundToInt() else 0
        if (duration > 0) {
            if (paper == null) return@LaunchedEffect
            // Submit the first lyric layout before starting the clock. A cold
            // text or shader pass must not consume the middle of the wash.
            if (lyrics && depth.value == 0f) withFrameNanos { }
            depth.animateTo(target, tween(duration, easing = LinearEasing))
        } else depth.snapTo(target)
    }
    val hasCover by remember(depth) { derivedStateOf { depth.value < 1f } }
    val hasLyrics by remember(depth) { derivedStateOf { depth.value > 0f } }
    val active = LocalPlayerActive.current
    Box(modifier) {
        if (!lyrics || hasCover) {
            CompositionLocalProvider(LocalPlayerActive provides (active && !lyrics)) {
                // Include the shadow in the mask. Remove the offscreen layer at rest
                // so the capsule-to-cover flight can still cross the panel bounds.
                val texture = paper
                cover(Modifier.fillMaxSize().inactivePlayer(lyrics), when {
                    !animated || (!lyrics && !hasLyrics) -> Modifier
                    texture != null -> Modifier.inkMask(texture, depth.asState(), erase = true)
                    lyrics -> Modifier
                    else -> Modifier.graphicsLayer { alpha = 0f }
                })
            }
        }
        if (lyrics || hasLyrics) {
            CompositionLocalProvider(LocalPlayerActive provides (active && lyrics)) {
                words(Modifier.fillMaxSize().inactivePlayer(!lyrics).zIndex(if (lyrics) 1f else -1f)
                    .graphicsLayer {
                        val shown = depth.value.revealBetween(.20f, 1f)
                        // The lyric edge mask already isolates the list.
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                        alpha = shown
                        translationY = (1f - shown) * size.height * .045f
                    })
            }
        }
    }
}
