package cn.flc.bk

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.flc.bk.player.LocalPlayerMotion
import kotlin.math.roundToInt
import org.json.JSONObject

// Use the desktop editor's bounds for group spacing, panel padding and sidebar corners.
// Keep the previously accepted mobile ranges for older themes. Only full rounding allows 9999px.
internal data class SizeField(val label: String, val range: IntRange) {
    fun accepts(value: Double) = value in range.first.toDouble()..range.last.toDouble()
}

internal val sizeFields = mapOf(
    "radius-sm" to SizeField("小控件圆角", 0..24),
    "radius-md" to SizeField("卡片圆角", 0..32),
    "radius-lg" to SizeField("面板圆角", 0..40),
    "radius-full" to SizeField("胶囊圆角", 0..9999),
    "sidebar-radius" to SizeField("宽屏侧栏圆角", 0..32),
    "spacing-xs" to SizeField("紧凑间距", 2..12),
    "spacing-sm" to SizeField("小间距", 4..20),
    "spacing-md" to SizeField("常规间距", 8..32),
    "spacing-lg" to SizeField("分组间距", 12..40),
    "spacing-xl" to SizeField("面板留白", 20..56),
    "font-size-xs" to SizeField("辅助文字", 10..16),
    "font-size-sm" to SizeField("曲目与表单文字", 12..20),
    "font-size-base" to SizeField("正文", 14..24),
    "font-size-lg" to SizeField("面板标题", 16..28),
    "font-size-xl" to SizeField("分组标题", 18..34),
    "font-size-2xl" to SizeField("大标题", 20..40)
)
private val cssSize = Regex("""(\d{1,4}(?:\.\d{1,6})?|\.\d{1,6})(px|rem|em)""")
private val transition = Regex(
    """(\d{1,3}(?:\.\d{1,3})?)(ms|s)\s+(?:linear|ease(?:-in|-out|-in-out)?|cubic-bezier\([\d.,\s-]{7,64}\))"""
)
internal val families = mapOf("sans-serif" to "无衬线", "serif" to "衬线", "monospace" to "等宽")

/** CSS font stacks may include comma-containing quoted names. Skip all named fonts, including
 * quoted names that resemble a generic family. Keep only the first usable system fallback.
 */
private fun genericFamily(raw: String): String? {
    if (raw.length !in 1..512 || raw.any { it in "(){};:/\\@<>" || it.isISOControl() }) return null
    var quote: Char? = null
    var start = 0
    var selected: String? = null
    for ((index, ch) in (raw + ',').withIndex()) {
        when {
            quote != null -> if (ch == quote) quote = null
            ch == '\'' || ch == '"' -> quote = ch
            ch == ',' -> {
                val face = raw.substring(start, index).trim().lowercase()
                if (face.isEmpty()) return null
                if (selected == null) selected = when (face) {
                    "system-ui", "ui-sans-serif", "sans-serif" -> "sans-serif"
                    "ui-serif", "serif" -> "serif"
                    "ui-monospace", "monospace" -> "monospace"
                    else -> null
                }
                start = index + 1
            }
        }
    }
    return selected.takeIf { quote == null }
}

private fun Float.cssNumber() = toString().removeSuffix(".0")

// Standalone Material components (for example isolated lyric/gesture tests) keep their own defaults.
internal val LocalDesktopStyle = staticCompositionLocalOf { DesktopStyle() }

/** Fade only decorative art. The text, target and placeholder are available from frame one.
 * Stop and release the layer on completion or if PlayerStage disables motion.
 */
@Composable
internal fun Modifier.themeArtwork(key: Any = Unit): Modifier {
    val duration = LocalDesktopStyle.current.transitionMs?.takeIf { it > 0 } ?: return this
    val allowed = LocalPlayerMotion.current && LocalWindowInfo.current.isWindowFocused
    var finished by remember(key, duration) { mutableStateOf(!allowed) }
    if (finished) return this
    val opacity = remember(key, duration) { Animatable(0f) }
    LaunchedEffect(opacity, allowed) {
        if (allowed) opacity.animateTo(1f, tween(duration))
        finished = true
    }
    return if (allowed) graphicsLayer { alpha = opacity.value } else this
}

internal val playerColorFields = linkedMapOf(
    "background" to "全屏底色", "text" to "曲名与播放键", "text-secondary" to "歌手与音质",
    "text-muted" to "时间与状态", "control" to "控制图标", "track" to "剩余轨道",
    "favorite" to "已喜欢", "play-hover" to "播放键悬停"
)
private val lyricFields = listOf("accent", "pending", "line", "translation") + playerColorFields.keys
private val rgba = Regex(
    """rgba\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d(?:\.\d{1,6})?|\.\d{1,6})\s*\)""",
    RegexOption.IGNORE_CASE
)
private val hexAlpha = Regex("#(?:[A-Fa-f0-9]{4}|[A-Fa-f0-9]{8})")

/** Desktop eight-digit CSS colors end with alpha. Keep the normalized ARGB value for export,
 * separately from the opaque, contrast-adjusted text painted over a moving player background.
 */
private fun lyricArgb(raw: String): Int? {
    if (raw.length > 80) return null
    val value = raw.trim()
    parseColorToken(value)?.let { return it or 0xff000000.toInt() }
    if (hexAlpha.matches(value)) {
        val digits = value.drop(1).let { if (it.length == 4) it.map { c -> "$c$c" }.joinToString("") else it }
        val alpha = digits.takeLast(2).toInt(16)
        return if (alpha == 0) null else (alpha shl 24) or digits.take(6).toInt(16)
    }
    val (r, g, b, a) = rgba.matchEntire(value)?.destructured ?: return null
    val rgb = parseColorToken("rgb($r,$g,$b)") ?: return null
    val alpha = (a.toDouble().takeIf { it in 0.0..1.0 }?.times(255) ?: return null).roundToInt()
    return if (alpha == 0) null else (alpha shl 24) or rgb
}

internal fun desktopLyrics(tokens: JSONObject): Map<String, Int> = buildMap {
    for (field in lyricFields) {
        val source = tokens.opt("--lyric-$field") as? String ?: continue
        lyricArgb(source)?.let { put(field, it) }
    }
}

internal fun JSONObject.putDesktopLyrics(colors: Map<String, Int>) {
    for (field in lyricFields) {
        val argb = colors[field] ?: continue
        val rgb = (argb and 0xffffff).toString(16).padStart(6, '0')
        val alpha = argb ushr 24
        if (alpha != 0) put("--lyric-$field", "#$rgb" + if (alpha == 255) "" else alpha.toString(16).padStart(2, '0'))
    }
}

/** Only normalized measurements and a generic font can round-trip. No desktop font paths or CSS. */
internal data class DesktopStyle(
    val sizes: Map<String, Float> = emptyMap(),
    val family: String? = null,
    val transitionMs: Int? = null
) {
    val mapped get() = sizes.size + listOfNotNull(family, transitionMs).size
    val familyLabel get() = families[family]
    fun space(key: String, fallback: Int) = sizes["spacing-$key"]?.dp ?: fallback.dp
    fun fontSize(key: String, fallback: Int) = sizes["font-size-$key"]?.sp ?: fallback.sp
    fun lineHeight(key: String, fallback: Int) = sizes["font-size-$key"]?.let { (it * 1.4f).sp } ?: fallback.sp
    fun pill(fallback: Int) = RoundedCornerShape(sizes["radius-full"]?.dp ?: fallback.dp)
    fun sidebar(fallback: Int) = RoundedCornerShape(sizes["sidebar-radius"]?.dp ?: fallback.dp)

    /** Include resets. A sparse theme replaces the previous import instead of inheriting it. */
    fun changesFrom(current: DesktopStyle): List<String> = buildList {
        fun change(label: String, before: String?, after: String?) {
            if (before != after) add("$label · ${before ?: "默认"} → ${after ?: "默认"}")
        }
        change("系统字体", current.familyLabel, familyLabel)
        for ((name, field) in sizeFields) {
            val unit = if (name.startsWith("font-size-")) "sp" else "dp"
            fun value(style: DesktopStyle) = style.sizes[name]?.let { "${it.cssNumber()} $unit" }
            change(field.label, value(current), value(this@DesktopStyle))
        }
        change("过渡时间", current.transitionMs?.let { "$it ms" }, transitionMs?.let { "$it ms" })
    }

    fun appendTo(tokens: JSONObject) {
        sizes.forEach { (name, size) ->
            if (sizeFields[name]?.accepts(size.toDouble()) == true) tokens.put("--$name", "${size.cssNumber()}px")
        }
        family?.takeIf { it in families }?.let { tokens.put("--font-family", it) }
        transitionMs?.takeIf { it in 0..900 }?.let { tokens.put("--transition-base", "${it}ms ease-in-out") }
    }

    fun shapes(): Shapes {
        val base = Shapes()
        fun corner(name: String) = sizes["radius-$name"]?.let { RoundedCornerShape(it.dp) }
        return base.copy(small = corner("sm") ?: base.small, medium = corner("md") ?: base.medium,
            large = corner("lg") ?: base.large)
    }

    fun typography(): Typography {
        val base = Typography()
        val face = when (family) {
            "monospace" -> FontFamily.Monospace
            "serif" -> FontFamily.Serif
            "sans-serif" -> FontFamily.SansSerif
            else -> null
        }
        fun TextStyle.applySize(key: String? = null): TextStyle {
            val size = sizes["font-size-$key"]
            return copy(fontFamily = face ?: fontFamily, fontSize = size?.sp ?: fontSize,
                lineHeight = if (size == null) lineHeight else (size * 1.4f).sp)
        }
        return base.copy(
            labelSmall = base.labelSmall.applySize("xs"), labelMedium = base.labelMedium.applySize("xs"),
            labelLarge = base.labelLarge.applySize("sm"), bodySmall = base.bodySmall.applySize("xs"),
            bodyMedium = base.bodyMedium.applySize("sm"), bodyLarge = base.bodyLarge.applySize("base"),
            titleSmall = base.titleSmall.applySize("sm"), titleMedium = base.titleMedium.applySize("base"),
            titleLarge = base.titleLarge.applySize("lg"), headlineSmall = base.headlineSmall.applySize("xl"),
            headlineMedium = base.headlineMedium.applySize("2xl"), headlineLarge = base.headlineLarge.applySize(),
            displaySmall = base.displaySmall.applySize(), displayMedium = base.displayMedium.applySize(),
            displayLarge = base.displayLarge.applySize()
        )
    }
}

/** Accept bounded desktop units. Unsupported dimensions, functions and motion curves stay on the PC. */
internal fun desktopStyle(tokens: JSONObject): DesktopStyle {
    val sizes = buildMap {
        sizeFields.forEach { (name, field) ->
            val text = (tokens.opt("--$name") as? String)?.trim() ?: return@forEach
            val (amount, unit) = cssSize.matchEntire(text)?.destructured ?: return@forEach
            val size = amount.toDouble() * (if (unit == "px") 1 else 16)
            // Compose converts dp/sp at the device's density. Rounding to a whole logical unit
            // here would lose several physical pixels on high-density displays.
            if (field.accepts(size)) put(name, (size * 1000).roundToInt() / 1000f)
        }
    }
    val family = (tokens.opt("--font-family") as? String)?.let(::genericFamily)
    val duration = (tokens.opt("--transition-base") as? String)
        ?.let { transition.matchEntire(it.trim()) }?.destructured?.let { (amount, unit) ->
            (amount.toDouble() * (if (unit == "s") 1000 else 1))
                .takeIf { it in 0.0..900.0 }?.roundToInt()
        }
    return DesktopStyle(sizes, family, duration)
}
