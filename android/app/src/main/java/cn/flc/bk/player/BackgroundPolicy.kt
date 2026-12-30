package cn.flc.bk.player

import cn.flc.bk.contrast
import cn.flc.bk.mixRgb
import androidx.compose.animation.core.CubicBezierEasing
import kotlin.math.sqrt
import kotlin.math.roundToInt

/** Storage values are stable across UI labels and backup revisions. No document address belongs here. */
internal val playerBackgroundNames: Map<String, String> = linkedMapOf(
    "glow" to "柔和光晕", "cover" to "封面", "frosted" to "毛玻璃",
    "acrylic" to "亚克力", "custom" to "自选图", "main" to "主背景", "quicksand" to "流沙"
)

internal enum class ArtworkDetail(val side: Int, val smallSide: Int) {
    Accent(48, 48), Texture(96, 64), Cover(720, 384)
}

internal data class PlayerBackground(
    val mode: String = "frosted",
    val strength: Int = 100,
    val motion: Boolean = true,
    val flow: Boolean = false
) {
    val coverBase get() = mode != "glow" && mode != "custom" && mode != "main"
    val usesCover get() = coverBase || flow
    val moves get() = mode == "glow" || mode == "quicksand" || flow

    fun detail(editing: Boolean): ArtworkDetail = when {
        editing -> ArtworkDetail.Cover
        !usesCover || strength == 0 -> ArtworkDetail.Accent
        mode == "cover" -> ArtworkDetail.Cover
        else -> ArtworkDetail.Texture
    }

    fun resolved(hasCover: Boolean, hasImage: Boolean): PlayerBackground = when {
        mode == "custom" && !hasImage || coverBase && !hasCover ->
            copy(mode = "glow", motion = false, flow = false)
        flow && !hasCover -> copy(flow = false)
        else -> this
    }

    fun animate(playing: Boolean, visible: Boolean, reduced: Boolean): Boolean =
        moves && motion && strength > 0 && playing && visible && !reduced

    companion object {
        fun from(mode: String?, strength: Int, motion: Boolean) = PlayerBackground(
            mode?.takeIf { it in playerBackgroundNames } ?: "frosted",
            strength.takeIf { it in 0..100 } ?: 100,
            motion
        )
    }
}

/** Bound image opacity first. Check both main text and inactive lyric lines over the least favorable pixels. */
internal class BackdropContrast(background: Int, dark: Boolean) {
    val maxShare = if (dark) .24f else .30f
    private val ink = if (dark) 0xffffff else 0
    private val paper = ink xor 0xffffff

    private fun fits(base: Int, color: Int, alpha: Float): Boolean {
        val worst = mixRgb(base, ink, maxShare)
        return contrast(mixRgb(worst, color, alpha), worst) >= 4.5
    }

    val base = (0..20).firstNotNullOf { step ->
        mixRgb(background, paper, step / 20f).takeIf { fits(it, ink, .68f) }
    }

    fun readable(color: Int, alpha: Float = 1f): Int =
        (0..40).firstNotNullOfOrNull { step ->
            mixRgb(color, ink, step / 40f).takeIf { fits(base, it, alpha) }
        } ?: ink
}

private val flowEase = CubicBezierEasing(.42f, 0f, .58f, 1f)

/** CSS ease-in-out with alternating directions and a negative animation delay.
 * Use integer media-independent elapsed time so pause/resume never advances the phase.
 */
internal fun driftFraction(elapsedMs: Long, halfPeriodMs: Int, offsetMs: Int = 0): Float {
    val cycle = 2L * halfPeriodMs
    val phase = (elapsedMs % cycle + offsetMs) % cycle
    return flowEase.transform(minOf(phase, cycle - phase).toFloat() / halfPeriodMs)
}

/** Separable box blur on a bounded thumbnail. Clamping edge pixels avoids a dark frame on Android 8–11. */
internal fun softenPixels(pixels: IntArray, width: Int, height: Int, radius: Int): IntArray {
    require(width in 1..96 && height in 1..96 && pixels.size == width * height && radius in 1..16)
    val span = radius * 2 + 1
    val scratch = IntArray(pixels.size)
    val result = IntArray(pixels.size)
    fun pass(source: IntArray, target: IntArray, rows: Int, length: Int, step: Int, stride: Int) {
        for (row in 0 until rows) {
            val start = row * stride
            var a = 0
            var r = 0
            var g = 0
            var b = 0
            fun add(x: Int, sign: Int) {
                val p = source[start + x.coerceIn(0, length - 1) * step]
                a += sign * (p ushr 24)
                r += sign * (p ushr 16 and 255)
                g += sign * (p ushr 8 and 255)
                b += sign * (p and 255)
            }
            for (i in -radius..radius) add(i, 1)
            for (x in 0 until length) {
                target[start + x * step] = (a / span shl 24) or (r / span shl 16) or (g / span shl 8) or (b / span)
                add(x - radius, -1)
                add(x + radius + 1, 1)
            }
        }
    }
    repeat(2) {
        pass(if (it == 0) pixels else result, scratch, height, width, 1, width)
        pass(scratch, result, width, height, width, 1)
    }
    return result
}

/** Bake the second stream's soft edge into its tiny texture, avoiding full-window offscreen masks. */
internal fun featherPixels(pixels: IntArray, width: Int, height: Int): IntArray {
    require(width in 1..96 && height in 1..96 && pixels.size == width * height)
    return IntArray(pixels.size) { index ->
        // Desktop ellipse at 62% 46%, solid through 12%, transparent at 64%.
        val x = ((index % width + .5f) / width - .62f) / .62f
        val y = ((index / width + .5f) / height - .46f) / .54f
        val radius = sqrt((x * x + y * y) * .5f)
        val fraction = ((.64f - radius) / .52f).coerceIn(0f, 1f)
        val alpha = ((pixels[index] ushr 24) * fraction).roundToInt()
        (pixels[index] and 0xffffff) or (alpha shl 24)
    }
}
