package cn.flc.bk

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Sample the already decoded software bitmap once, only at the user's request. Do not
 * open the document again or recycle a source returned as-is by createScaledBitmap.
 */
internal suspend fun ImageBitmap.backgroundTheme(): ThemePreview? = withContext(Dispatchers.Default) {
    val source = asAndroidBitmap()
    val sample = Bitmap.createScaledBitmap(source, minOf(width, 48), minOf(height, 48), true)
    val pixels = IntArray(sample.width * sample.height)
    try {
        sample.getPixels(pixels, 0, sample.width, 0, 0, sample.width, sample.height)
    } finally {
        if (sample !== source) sample.recycle()
    }
    val colors = backgroundPalette(pixels) ?: return@withContext null
    ThemePreview("背景取色", colors, colors.colors.size + 1, 0, generated = true)
}

private fun grayFromLuminance(value: Double): Int {
    val channel = if (value <= .0031308) value * 12.92 else 1.055 * value.pow(1 / 2.4) - .055
    return (channel * 255).roundToInt().coerceIn(0, 255) * 0x010101
}

/** Like desktop, choose the base by median lightness, then tint by up to 30% and set
 * a photo-dependent default opacity. The maximum Android veil exposure still applies
 * after the user replaces the image or overrides its opacity, so check both extremes.
 */
internal fun backgroundPalette(pixels: IntArray): Palette? {
    if (pixels.size !in 1..64 * 64) return null
    val light = pixels.filter { it ushr 24 >= 128 }.map(::themeLuminance).sorted()
    if (light.isEmpty()) return null
    fun percentile(percent: Int) = light[light.lastIndex * percent / 100]
    val median = percentile(50)
    val dark = median < .30
    val seed = coverAccent(pixels) ?: grayFromLuminance(median)
    val low = percentile(10)
    val high = percentile(90)
    val exposure = if (dark) high else 1 - low
    val opacity = ((if (dark) .31 else .44) - exposure * .11 - (high - low) * .035)
    val base = palette(dark)
    val ink = if (dark) 0xffffff else 0
    val surfaces = listOf("background", "background-light", "background-lighter")
    for (strength in 30 downTo 0) {
        val fields = base.colors.toMutableMap()
        for (key in surfaces + "border") fields[key] = mixRgb(fields.getValue(key), seed, strength / 100f)
        val plain = surfaces.map { fields.getValue(it) }
        val targets = plain + mixRgb(plain.first(), ink, MAX_WALLPAPER_SHARE)
        val all = targets + targets.map { mixRgb(it, ink, .10f) }
        fun readable(color: Int) = all.all { contrast(color, it) >= 4.5 }
        if (!readable(ink)) continue
        for (key in listOf("primary", "text", "text-secondary", "error")) {
            val preferred = mixRgb(fields.getValue(key), seed, .30f)
            fields[key] = (0..40).firstNotNullOf { step ->
                mixRgb(preferred, ink, step / 40f).takeIf(::readable)
            }
        }
        val main = fields.getValue("primary")
        fields["on-primary"] = if (contrast(main, 0) >= contrast(main, 0xffffff)) 0 else 0xffffff
        return Palette(dark, fields, wallpaperOpacity = (opacity * 100).roundToInt() / 100.0)
    }
    return null
}
