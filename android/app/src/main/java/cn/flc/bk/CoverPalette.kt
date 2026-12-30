package cn.flc.bk

import kotlin.math.roundToInt

/** Match neighboring hue groups on a bounded, opaque-enough thumbnail. Ignore small logos and noise. */
internal fun coverAccent(pixels: IntArray): Int? {
    if (pixels.size !in 1..64 * 64) return null
    val groups = Array(24) { IntArray(4) }
    var visible = 0
    for (pixel in pixels) {
        if ((pixel ushr 24) < 128) continue
        visible++
        val red = pixel ushr 16 and 255
        val green = pixel ushr 8 and 255
        val blue = pixel and 255
        val high = maxOf(red, green, blue)
        val chroma = high - minOf(red, green, blue)
        if (chroma < 12 || high < 22) continue
        val hue = when (high) {
            red -> (green - blue) / chroma.toFloat()
            green -> 2f + (blue - red) / chroma.toFloat()
            else -> 4f + (red - green) / chroma.toFloat()
        }
        val group = groups[((hue + 6f) * 4).toInt() % 24]
        group[0] += red
        group[1] += green
        group[2] += blue
        group[3]++
    }
    if (visible == 0 || visible * 10 < pixels.size) return null
    var best = IntArray(4)
    for (i in groups.indices) {
        val merged = IntArray(4) { channel ->
            groups[(i + 23) % 24][channel] + groups[i][channel] + groups[(i + 1) % 24][channel]
        }
        if (merged[3] > best[3]) best = merged
    }
    if (best[3] == 0) return null
    val rgb = IntArray(3) { (best[it].toDouble() / best[3]).roundToInt() }
    val minimum = if (rgb.max() - rgb.min() >= 24) .08 else .28
    if (best[3] < visible * minimum) return null
    return (rgb[0] shl 16) or (rgb[1] shl 8) or rgb[2]
}

internal fun mixRgb(first: Int, second: Int, weight: Float): Int {
    fun channel(shift: Int): Int {
        val a = first ushr shift and 255
        val b = second ushr shift and 255
        return (a + (b - a) * weight).roundToInt().coerceIn(0, 255)
    }
    return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

/** Preserve the chosen light/dark mode. Recheck contrast even over the worst permitted wallpaper. */
internal fun coverPalette(dark: Boolean, seed: Int, wallpaper: Boolean = false): Palette {
    val fallback = palette(dark)
    val colors = fallback.colors.toMutableMap()
    val ink = if (dark) 0xffffff else 0
    val surfaces = mutableListOf<Int>()
    for (key in listOf("background", "background-light", "background-lighter")) {
        val color = mixRgb(colors.getValue(key), seed, if (dark) .10f else .08f)
        colors[key] = color
        surfaces += color
    }
    if (wallpaper) surfaces += mixRgb(colors.getValue("background"), ink, MAX_WALLPAPER_SHARE)
    // Also check an active navigation item, which paints a translucent accent over its surface.
    val targets = surfaces + surfaces.map { mixRgb(it, ink, .10f) }
    fun readable(color: Int): Int? {
        for (step in 0..40) {
            val candidate = mixRgb(color, ink, step / 40f)
            if (targets.all { contrast(candidate, it) >= 4.5 }) return candidate
        }
        return null
    }
    val main = readable(seed) ?: return fallback
    colors["primary"] = main
    colors["on-primary"] = if (contrast(main, 0) >= contrast(main, 0xffffff)) 0 else 0xffffff
    for (key in listOf("text", "text-secondary", "error")) {
        colors[key] = readable(colors.getValue(key)) ?: return fallback
    }
    return Palette(dark, colors)
}

internal const val MAX_WALLPAPER_SHARE = .24f
