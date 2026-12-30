package cn.flc.bk.lyrics

import cn.flc.bk.contrast
import cn.flc.bk.mixRgb
import kotlin.math.abs

internal const val FLOATING_ACTIVE = "已唱颜色"
internal const val FLOATING_PENDING = "未唱颜色"
internal const val FLOATING_SECONDARY = "第二行颜色"

private val floatingHex = Regex("#[0-9a-fA-F]{6}")

/** Empty fields follow the selected overlay preset. Preserve the spelling of valid overrides. */
internal fun validFloatingColor(value: String): Boolean =
    value.isEmpty() || (value.length == 7 && floatingHex.matches(value))

/** Opaque Android text colors. The preview, backup review and system view share this decision. */
internal data class FloatingInk(
    val active: Int, val pending: Int, val secondary: Int, val adjusted: List<String>
)

/** Keep the original color when legible. If two repaired colors coincide, leave the
 * highlighted text intact and separate the unplayed text as on the full lyrics page.
 */
internal fun FloatingOptions.resolveFloatingInk(): FloatingInk {
    // The 90% black glyph outline over a white screen is at most #191919. With no
    // outline the user controls overlaid colors directly, since the app below is unknown.
    fun readable(rgb: Int): Int = if (effects.strokeWidth == 0) rgb and 0xffffff
        else (0..40).firstNotNullOf { step ->
            mixRgb(rgb, 0xffffff, step / 40f).takeIf { contrast(it, 0x191919) >= 4.5 }
        }
    fun channel(value: String, preset: Int) =
        if (value.isEmpty()) preset and 0xffffff else value.substring(1).toInt(16)
    val highlight = channel(activeColor, colors.active)
    val text = channel(textColor, 0xffffff)
    val caption = channel(translationColor, colors.secondary)
    val active = readable(highlight)
    val secondary = readable(caption)
    fun distance(rgb: Int) = maxOf(
        abs((active shr 16) - (rgb shr 16)),
        abs((active shr 8 and 255) - (rgb shr 8 and 255)),
        abs((active and 255) - (rgb and 255))
    )
    val pending = readable(text).takeIf { distance(it) >= 40 }
        ?: listOf(0xffffff, colors.active, colors.secondary, 0x16b9ff, 0xffcc33)
            .map(::readable).maxBy(::distance)
    val adjusted = buildList {
        if (active != highlight) add(FLOATING_ACTIVE)
        if (pending != text) add(FLOATING_PENDING)
        if (secondary != caption) add(FLOATING_SECONDARY)
    }
    fun opaque(rgb: Int) = rgb or 0xff000000.toInt()
    return FloatingInk(opaque(active), opaque(pending), opaque(secondary), adjusted)
}
