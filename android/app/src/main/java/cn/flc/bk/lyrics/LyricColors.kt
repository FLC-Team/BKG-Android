package cn.flc.bk.lyrics

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import cn.flc.bk.Palette
import cn.flc.bk.contrast
import cn.flc.bk.mixRgb
import cn.flc.bk.playerColorFields
import cn.flc.bk.player.BackdropContrast
import kotlin.math.abs

/** Only the in-app lyrics use the desktop roles. The overlay sits on an unrelated window. */
internal data class LyricInk(
    val background: Color,
    val accent: Color,
    val pending: Color,
    val line: Color,
    val translation: Color
)

internal val LocalLyricInk = staticCompositionLocalOf<LyricInk?> { null }

/** The full-screen surface passes these colors explicitly. Capsule, queue and error colors
 * continue to come from Material even when their buttons use the same composables.
 */
internal data class ControlInk(
    val background: Color,
    val title: Color,
    val secondary: Color,
    val muted: Color,
    val control: Color,
    val track: Color,
    val favorite: Color,
    val progress: Color,
    val playIcon: Color,
    val playHover: Color,
    val themedPlay: Boolean,
    val adjusted: Set<String>
)

private fun opaque(rgb: Int) = Color(rgb or 0xff000000.toInt())
private fun Int.over(base: Int) = mixRgb(base, this, (this ushr 24) / 255f)

/** Allow a desktop base tint without overriding the chosen image, motion or image strength. */
private fun Palette.playerBase(): Int {
    val app = colors.getValue("background")
    return lyrics["background"]?.over(app) ?: app
}

internal fun Palette.playerContrast() = BackdropContrast(playerBase(), dark)

/** Resolve the preview and live controls together. Text and the main play glyph require 4.5:1.
 * A 3:1 floor for non-text graphics keeps the thinner rail visibly behind the elapsed segment.
 */
internal fun Palette.controlInk(): ControlInk? {
    if (lyrics.keys.none { it in playerColorFields }) return null
    val guard = playerContrast()
    val foreground = if (dark) 0xffffff else 0
    val worst = mixRgb(guard.base, foreground, guard.maxShare)
    val adjusted = mutableSetOf<String>()
    if ("background" in lyrics && guard.base != playerBase()) adjusted += "background"
    fun graphic(rgb: Int): Int = (0..40).firstNotNullOf { step ->
        mixRgb(rgb, foreground, step / 40f).takeIf { contrast(it, worst) >= 3 }
    }
    fun role(name: String, fallback: Int, graphicOnly: Boolean = false): Int {
        val source = lyrics[name]?.over(guard.base) ?: return fallback
        val result = if (graphicOnly) graphic(source) else guard.readable(source)
        if (source != result) adjusted += name
        return result
    }
    val title = role("text", guard.readable(colors.getValue("text"), .68f))
    val secondary = guard.readable(colors.getValue("text-secondary"))
    val fill = if ("text" in lyrics) title else guard.readable(colors.getValue("primary"))
    val themedPlay = "text" in lyrics || "play-hover" in lyrics
    val icon = if (themedPlay) guard.base else if (contrast(fill, 0) >= 4.5) 0 else 0xffffff
    val track = role("track", graphic(guard.base), graphicOnly = true)
    // An opaque theme can give both halves precisely the same color. Keep a luminance
    // difference even on a gray display. The thumb has an additional outline in the view.
    val rail = if (contrast(track, fill) >= 1.35) track else {
        if ("track" in lyrics) adjusted += "track"
        listOf(graphic(guard.base), foreground).maxBy { contrast(it, fill) }
    }
    return ControlInk(
        background = opaque(guard.base),
        title = opaque(title),
        secondary = opaque(role("text-secondary", secondary)),
        muted = opaque(role("text-muted", secondary)),
        control = opaque(role("control", guard.readable(colors.getValue("text"), .68f), graphicOnly = true)),
        track = opaque(rail),
        favorite = opaque(role("favorite", guard.readable(colors.getValue("error")), graphicOnly = true)),
        progress = opaque(fill),
        playIcon = opaque(icon),
        playHover = opaque(role("play-hover", fill)),
        themedPlay = themedPlay,
        adjusted = adjusted
    )
}

/** Resolve once per theme. Flatten desktop alpha onto the player's protected base, then check
 * the worst allowed cover pixel. The preview and the actual lyrics share the resulting colors.
 */
internal fun Palette.lyricInk(): LyricInk? {
    if (lyrics.keys.none { it == "background" || it !in playerColorFields }) return null
    val guard = playerContrast()
    val text = colors.getValue("text")
    fun ink(field: String, fallback: Int): Int {
        val rgb = lyrics[field]?.over(guard.base) ?: fallback
        return guard.readable(rgb)
    }
    val primary = colors.getValue("primary")
    val accent = ink("accent", primary)
    fun distance(rgb: Int): Int = maxOf(
        abs((accent shr 16) - (rgb shr 16)),
        abs((accent shr 8 and 255) - (rgb shr 8 and 255)),
        abs((accent and 255) - (rgb and 255))
    )
    // Low-contrast corrections can collapse two originally different colors. Keep progress visible.
    fun distinct(rgb: Int): Int {
        if (distance(rgb) >= 40) return rgb
        return listOf(text, primary, 0x16b9ff, 0xffcc33, 0xffffff, 0)
            .map { guard.readable(it) }.maxBy { distance(it) }
    }
    return LyricInk(
        opaque(guard.base), opaque(accent),
        opaque(distinct(ink("pending", mixRgb(guard.base, text, .62f)))),
        opaque(distinct(ink("line", mixRgb(guard.base, text, .68f)))),
        opaque(ink("translation", text))
    )
}
