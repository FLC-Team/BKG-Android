package cn.flc.bk.lyrics

import android.os.Build
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

/** Desktop uses viewport width and height independently. Keep Android text scalable
 * by the OS and enforce a 16 sp reading floor even in landscape split-screen.
 * This is a display copy. Never feed the adjusted value back into settings or backups.
 */
internal fun LyricSettings.forViewport(widthDp: Int, heightDp: Int): LyricSettings {
    if (!fitLyricSize) return this
    val w = maxOf(.625f, widthDp * .022f / 32f)
    val h = maxOf(.7f, heightDp / 800f)
    val effective = (size * minOf(1f, w, h)).roundToInt().coerceAtLeast(16)
    return copy(size = effective, fitLyricSize = false)
}

@Composable
internal fun LyricSettings.forCurrentWindow(): LyricSettings {
    val configuration = LocalConfiguration.current
    val width = configuration.screenWidthDp
    val height = configuration.screenHeightDp
    return remember(this, width, height) { forViewport(width, height) }
}

/** Measure at maximum size, then scale the inner text without changing glyph
 * bounds, wrapping, row positions or the touch target.
 */
private const val CURRENT_SCALE = 1.125f
internal val LyricSettings.lyricSize get() = (if (wheel) size.toFloat() else size * CURRENT_SCALE).sp
internal val LyricSettings.lyricHeight get() = (lyricSize.value * 1.35f).sp
internal val LyricSettings.lyricGap get() = (spacing + if (wheel) 0 else 20).dp

/** A live wheel aligns every voice and caption to the outside end of the hand.
 * Saved Start/End and Center belong to straight mode, including a temporary fallback.
 */
internal fun LyricSettings.atWheel(wheel: LyricWheel?, direction: LayoutDirection): LyricSettings {
    if (wheel == null) return this
    val end = wheel.mirrored == (direction == LayoutDirection.Rtl)
    return if (!centered && alignEnd == end) this else copy(centered = false, alignEnd = end)
}

/** Keep the mask inside the lyric viewport. DstIn must never erase the player's
 * background or footer. Omit the extra layer when motion is disabled or a row has focus.
 */
internal fun Modifier.lyricEdges(wheel: Boolean, enabled: Boolean): Modifier {
    if (!enabled) return this
    val edge = if (wheel) .08f else .12f
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val mask = Brush.verticalGradient(
            0f to Color.Transparent, edge to Color.Black, 1f - edge to Color.Black, 1f to Color.Transparent
        )
        onDrawWithContent {
            drawContent()
            drawRect(mask, blendMode = BlendMode.DstIn)
        }
    }
}

// Weight belongs to the timed source line, independently of the scroll or focus position.
internal fun lyricWeight(current: Boolean) = if (current) FontWeight.SemiBold else FontWeight.Normal

/** Keep the aligned edge still while the text grows and shrinks, as in LyricView.css. */
internal fun LyricSettings.lyricOrigin(direction: LayoutDirection) = when {
    centered -> TransformOrigin.Center
    alignEnd == (direction == LayoutDirection.Ltr) -> TransformOrigin(1f, .5f)
    else -> TransformOrigin(0f, .5f)
}

private val scrollEase = CubicBezierEasing(.22f, 1f, .36f, 1f)
private val fadeEase = CubicBezierEasing(.25f, .1f, .25f, 1f)
internal fun lyricShift(seeking: Boolean, remainingMs: Long? = null) =
    tween<Float>(if (seeking) 240 else WheelPace.OLD.duration(remainingMs), easing = scrollEase)

/** Compare consecutive public samples only. Decoder paint and calibration changes
 * have their own clocks. A discontinuity may shorten a move but cannot end a drag.
 */
internal class LyricPublication(var previous: Long) {
    fun jumpsTo(next: Long): Boolean {
        val change = next - previous
        return change < -250L || change > 1_000L
    }
}

/** Allow the PC opacity and blur easings to run independently of a shortened
 * movement, stopping by the next boundary even on very dense verses.
 */
internal fun lyricFade(normalMs: Int, remainingMs: Long?): Int =
    if (remainingMs == null) normalMs else remainingMs.coerceIn(0L, normalMs.toLong()).toInt()

internal data class LyricDepth(val scale: Float = 1f, val opacity: Float = 1f, val blur: Float = 0f)

/** Use the wheel's actual fractional position so rotation, dimming and blur stop on
 * the same frame, including interrupted turns and the shorter pace of dense lines.
 */
internal fun wheelInkOpacity(relative: Float, neighbours: Int): Float {
    val portion = minOf(1f, abs(relative) / maxOf(2.6f, neighbours.toFloat()))
    return (1f - .44f * portion - .26f * portion * portion) * (1f - .08f * (-relative).coerceIn(0f, 1f))
}

private fun wheelBlur(relative: Float, neighbours: Int, percent: Int): Float {
    val distance = abs(relative)
    val portion = minOf(1f, distance / maxOf(2.6f, neighbours.toFloat()))
    return blurRadius(.14f * distance + .9f * portion * portion, percent)
}

internal fun GraphicsLayerScope.wheelInk(relative: Float, neighbours: Int, percent: Int, cache: LyricBlur) {
    if (!relative.isFinite()) {
        alpha = 0f
        renderEffect = null
        return
    }
    alpha = wheelInkOpacity(relative, neighbours)
    renderEffect = cache.effect(wheelBlur(relative, neighbours, percent))
}

/** Match the desktop multiplier, capping the native effect for high-density displays. */
private fun blurRadius(base: Float, percent: Int) = minOf(6f, base * percent.coerceIn(0, 100) / 25f)

/** Browsing moves the visual centre without giving a second line the singing voice's size. */
internal fun lyricDepth(
    relative: Int, widthDp: Int, percent: Int, wheelNeighbours: Int? = null, current: Boolean = relative == 0
): LyricDepth {
    if (current || (relative == 0 && wheelNeighbours != null)) return LyricDepth()
    if (relative == 0) return LyricDepth(scale = 1f / CURRENT_SCALE)
    val distance = abs(relative.toFloat())
    fun radius(value: Float) = blurRadius(value, percent)
    if (wheelNeighbours != null) {
        return LyricDepth(blur = wheelBlur(relative.toFloat(), wheelNeighbours, percent))
    }
    val width = widthDp.coerceAtLeast(0)
    val ratio = minOf(1f, width / 800f)
    return when {
        relative == -1 -> LyricDepth(.95f / CURRENT_SCALE, .9f, radius(minOf(2f, width / 600f)))
        relative < 0 -> LyricDepth(maxOf(.8f, 1f - distance * .1f) / CURRENT_SCALE,
            maxOf(.05f, 1f - distance * .2f), radius(minOf(5f, distance * 1.5f * ratio)))
        else -> LyricDepth(maxOf(.85f, 1f - distance * .08f) / CURRENT_SCALE,
            maxOf(.1f, 1f - distance * .15f), radius(minOf(3f, distance * .8f * ratio)))
    }
}

/** Only allocate effects used by the wheel preview. Adjacent frames and rows share
 * the same platform effect for a given eighth of a dp. No native resources on API < 31.
 */
internal class LyricBlur(private val density: Float) {
    private val effects = arrayOfNulls<BlurEffect>(49)
    fun effect(dp: Float): BlurEffect? {
        val index = (dp * 8f).roundToInt().coerceIn(effects.indices)
        if (index == 0 || Build.VERSION.SDK_INT < 31) return null
        val pixels = index * density / 8f
        return effects[index] ?: BlurEffect(pixels, pixels, TileMode.Decal).also { effects[index] = it }
    }
}

@Composable
internal fun rememberLyricBlur(): LyricBlur {
    val density = LocalDensity.current.density
    return remember(density) { LyricBlur(density) }
}

/** Apply motion and opacity once to the group, but soften each text run in its own draw pass. */
internal class LyricLayer(val transform: Modifier, val softness: State<Float>? = null)

/** Draw the already shaped glyphs as a centred soft shadow. Lyric rows then
 * need no full-width blur buffers. Read the radius in draw, never in composition.
 * Android takes the foreground alpha for opaque shadows, so keep the shadow's
 * own alpha when the underlying glyph is transparent.
 */
internal fun Modifier.lyricGlyphs(
    softness: State<Float>?, layout: State<TextLayoutResult?>, color: Color
): Modifier {
    if (softness == null) return this
    val ink = if (color.alpha == 1f) color.copy(alpha = 254f / 255) else color
    return drawWithContent {
        val radius = (softness.value * 8f).roundToInt().coerceIn(0, 48) * density / 8f
        val measured = if (radius > 0f) layout.value else null
        if (measured == null) drawContent()
        else drawText(measured, color = Color.Transparent, shadow = Shadow(ink, blurRadius = radius))
    }
}

/** Transform only the text layer. A scrub follows the same depth targets at the
 * shorter seek pace. The manually focused row and reduced motion stay clear.
 */
@Composable
internal fun lyricDepthLayer(
    settings: LyricSettings, relative: Int, enabled: Boolean, animate: Boolean, seeking: Boolean,
    neighbours: Int?, wheelPosition: (() -> Float)? = null, remainingMs: Long? = null,
    current: Boolean = relative == 0, clear: Boolean = false
): LyricLayer {
    if (!enabled) return LyricLayer(Modifier)
    if (neighbours != null && wheelPosition != null) {
        val softness = if (current || clear || Build.VERSION.SDK_INT < 31 || settings.activeBlur == 0) null
        else remember(wheelPosition, neighbours, settings.activeBlur) {
            derivedStateOf {
                val distance = wheelPosition()
                if (distance.isFinite()) wheelBlur(distance, neighbours, settings.activeBlur) else 0f
            }
        }
        return LyricLayer(Modifier.graphicsLayer {
            val distance = wheelPosition()
            alpha = if (distance.isFinite()) wheelInkOpacity(distance, neighbours) else 0f
        }, softness)
    }
    val origin = settings.lyricOrigin(LocalLayoutDirection.current)
    val width = LocalConfiguration.current.screenWidthDp
    val target = remember(settings.activeBlur, relative, neighbours, width, current, clear) {
        lyricDepth(relative, width, if (!clear && Build.VERSION.SDK_INT >= 31) settings.activeBlur else 0, neighbours, current)
    }
    if (!animate) return LyricLayer(Modifier.graphicsLayer {
        transformOrigin = origin
        scaleX = target.scale
        scaleY = target.scale
        alpha = target.opacity
    }, rememberUpdatedState(target.blur))
    val shift = lyricShift(seeking, remainingMs)
    val scaleFactor = animateFloatAsState(target.scale, shift, label = "歌词缩放")
    val opacity = animateFloatAsState(target.opacity, tween(lyricFade(300, remainingMs), easing = fadeEase), label = "歌词明暗")
    val softness = animateFloatAsState(target.blur, tween(lyricFade(220, remainingMs), easing = fadeEase), label = "歌词模糊")
    return LyricLayer(Modifier.graphicsLayer {
        transformOrigin = origin
        scaleX = scaleFactor.value
        scaleY = scaleFactor.value
        alpha = opacity.value
    }, softness)
}
