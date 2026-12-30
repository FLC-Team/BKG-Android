package cn.flc.bk

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import cn.flc.bk.lyrics.ControlInk
import cn.flc.bk.lyrics.LocalLyricInk
import cn.flc.bk.lyrics.controlInk
import cn.flc.bk.lyrics.lyricInk
import java.io.InputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

internal const val APPEARANCE = "appearance.v1"
private const val MAX_BYTES = 128 * 1024
private val modes = mapOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色")
private val presets = mapOf("bk" to "经典蓝", "cover" to "跟随封面", "pine" to "松林", "violet" to "鸢尾", "rose" to "蔷薇")
internal val tokenNames = listOf(
    "primary", "on-primary", "background", "background-light", "background-lighter",
    "text", "text-secondary", "border", "error"
)

internal fun Int.hexColor() = String.format(Locale.ROOT, "#%06x", this and 0xffffff)

internal data class Palette(
    val dark: Boolean,
    val colors: Map<String, Int>,
    val style: DesktopStyle = DesktopStyle(),
    val lyrics: Map<String, Int> = emptyMap(),
    val wallpaperOpacity: Double? = null
) {
    init { require(wallpaperOpacity == null || wallpaperOpacity in 0.0..1.0) }
    operator fun get(name: String) = Color(colors.getValue(name) or 0xff000000.toInt())
}

/** Corresponds to the two built-in BetterKuGou theme files. Store opaque colors as RGB. */
internal fun palette(dark: Boolean, preset: String = "bk"): Palette {
    val colors = if (dark) {
        listOf(0x377db6, 0xffffff, 0x1a1a1a, 0x2c2c2c, 0x3a3a3a, 0xffffff, 0xa0a0a0, 0x404040, 0xff4d4f)
    } else {
        listOf(0x3366ff, 0xffffff, 0xf5f7fb, 0xffffff, 0xedf1f7, 0x1f1f1f, 0x4a4a4a, 0xd9dce3, 0xff4d4f)
    }
    val result = tokenNames.zip(colors).toMap().toMutableMap()
    when (preset) {
        "pine" -> {
            result["primary"] = if (dark) 0x52b788 else 0x08754f
            result["background"] = if (dark) 0x14211d else 0xf0f7f4
            result["background-light"] = if (dark) 0x20352c else 0xffffff
        }
        "violet" -> result["primary"] = if (dark) 0xbba6ff else 0x7251c6
        "rose" -> result["primary"] = if (dark) 0xff99b3 else 0xbd355b
    }
    if (dark && preset in setOf("pine", "violet", "rose")) result["on-primary"] = 0x121722
    return Palette(dark, result)
}

internal data class ThemePreview(
    val name: String, val palette: Palette, val mapped: Int, val ignored: Int,
    val generated: Boolean = false, val packageId: String? = null,
    val originalOnPrimary: Int? = null
)

// Never save the raw document or its URI. A restored preview still requires confirmation,
// with identity and capacity checked against the newly loaded library.
internal val themePreviewSaver = listSaver<ThemePreview?, Any>(
    save = { item ->
        if (item == null) emptyList() else listOf(item.name, exportTheme(item.palette), item.mapped,
            item.ignored, item.generated, item.packageId.orEmpty(), item.originalOnPrimary ?: -1)
    },
    restore = {
        ThemePreview(it[0] as String, readThemePackage(it[1] as String, restoring = true).palette,
            it[2] as Int, it[3] as Int, it[4] as Boolean, (it[5] as String).ifEmpty { null },
            (it.getOrNull(6) as? Int)?.takeIf { rgb -> rgb in 0..0xffffff })
    }
)

internal fun parseColorToken(input: String): Int? {
    val value = input.trim()
    if (value.matches(Regex("#[a-fA-F0-9]{3}"))) {
        return value.drop(1).map { "$it$it" }.joinToString("").toInt(16)
    }
    if (value.matches(Regex("#[a-fA-F0-9]{6}([fF]{2})?"))) return value.substring(1, 7).toInt(16)
    val rgb = Regex("""rgb\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*\)""", RegexOption.IGNORE_CASE)
    val channels = rgb.matchEntire(value)?.groupValues?.drop(1)?.map { it.toInt() } ?: return null
    return if (channels.all { it in 0..255 }) channels.fold(0) { acc, channel -> acc * 256 + channel } else null
}

internal fun themeLuminance(rgb: Int): Double {
    fun channel(shift: Int): Double {
        val value = (rgb shr shift and 255) / 255.0
        return if (value <= .04045) value / 12.92 else ((value + .055) / 1.055).pow(2.4)
    }
    return channel(16) * .2126 + channel(8) * .7152 + channel(0) * .0722
}

internal fun contrast(left: Int, right: Int): Double {
    val a = themeLuminance(left)
    val b = themeLuminance(right)
    return (max(a, b) + .05) / (min(a, b) + .05)
}

/** Keep a bounded visual whitelist. CSS, URLs, arbitrary window fields and personal data never persist. */
internal fun parseTheme(source: String) = readThemePackage(source, restoring = false)

/** Preserve previously accepted device palettes on upgrade. New imports use stricter contrast criteria. */
internal fun readThemePackage(source: String, restoring: Boolean): ThemePreview {
    require(source.toByteArray().size <= MAX_BYTES) { "主题文件不能超过 128 KB" }
    // Bound recursion before invoking Android's JSON parser on a user-selected document.
    var depth = 0
    var quoted = false
    var escaped = false
    for (c in source) {
        when {
            escaped -> escaped = false
            quoted && c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            !quoted && (c == '{' || c == '[') -> require(++depth <= 8) { "主题包嵌套过深" }
            !quoted && (c == '}' || c == ']') -> require(--depth >= 0) { "主题文件结构无效" }
        }
    }
    require(!quoted && depth == 0) { "主题文件结构无效" }
    val json = JSONObject(source.removePrefix("\uFEFF"))
    require(json.opt("format") == "betterkugou-theme" && json.opt("schemaVersion") == 1) {
        "仅支持 BetterKuGou 第 1 版主题包"
    }
    val id = json.opt("id") as? String
    val name = (json.opt("name") as? String)?.trim().orEmpty()
    require(id != null && themeId.matches(id) &&
        name.length in 1..80 && name.none { it.isISOControl() }) { "主题标识或名称无效" }
    val base = json.optString("base")
    require(base == "light" || base == "dark") { "主题需要指定浅色或深色底色" }
    // Unlike the CSS tokens this is a numeric field on the desktop package itself.
    val opacity = if (json.has("wallpaperOpacity")) {
        val value = (json.opt("wallpaperOpacity") as? Number)?.toDouble()
        require(value != null && value in 0.0..1.0) { "主题背景不透明度必须是 0 至 1 之间的数字" }
        value
    } else null
    val tokens = json.optJSONObject("tokens") ?: throw IllegalArgumentException("没有主题配色")
    val initial = palette(base == "dark")
    val result = initial.colors.toMutableMap()
    var mapped = 0
    for (key in tokenNames) {
        val value = tokens.opt("--color-$key") as? String ?: continue
        val rgb = parseColorToken(value) ?: continue
        result[key] = rgb
        mapped++
    }
    val style = desktopStyle(tokens)
    val lyricTokens = desktopLyrics(tokens)
    mapped += style.mapped + lyricTokens.size
    require(mapped > 0) { "主题没有可用的配色或视觉参数" }
    for (surface in listOf("background", "background-light", "background-lighter")) {
        val minimum = if (restoring) 3.0 else 4.5
        require(contrast(result.getValue("text"), result.getValue(surface)) >= minimum &&
            (restoring || contrast(result.getValue("text-secondary"), result.getValue(surface)) >= 3)) {
            "主题文字与背景对比度过低，请调整文字或背景颜色"
        }
    }
    val primary = result.getValue("primary")
    val minimumPrimary = if (restoring) 2.0 else 3.0
    require(contrast(primary, result.getValue("background")) >= minimumPrimary) { "主题主色与背景过于接近" }
    val originalOnPrimary = result.getValue("on-primary").takeIf { contrast(primary, it) < 3 }
    if (originalOnPrimary != null) {
        result["on-primary"] = if (contrast(primary, 0) >= contrast(primary, 0xffffff)) 0 else 0xffffff
    }
    // The original Android exporter always emitted an accent equal to primary, including for
    // saved preferences. Treat that implicit fallback as before, without changing the player.
    val lyrics = if (lyricTokens["accent"] == (primary or 0xff000000.toInt())) lyricTokens - "accent" else lyricTokens
    return ThemePreview(name.themeLabel() ?: "导入的主题", Palette(initial.dark, result, style, lyrics, opacity),
        mapped + if (opacity == null) 0 else 1, tokens.length() - mapped, packageId = id,
        originalOnPrimary = originalOnPrimary)
}

/** Export normalized visual values alone. Cover identity, paths and desktop CSS never leave the device. */
internal fun exportTheme(palette: Palette): String {
    val tokens = JSONObject()
    for (key in tokenNames) tokens.put("--color-$key", palette.colors.getValue(key).hexColor())
    val primary = palette.colors.getValue("primary")
    tokens.put("--color-primary-rgb", listOf(16, 8, 0).joinToString(", ") { ((primary shr it) and 255).toString() })
    tokens.put("--lyric-accent", primary.hexColor())
    tokens.putDesktopLyrics(palette.lyrics)
    palette.style.appendTo(tokens)
    return JSONObject()
        .put("format", "betterkugou-theme")
        .put("schemaVersion", 1)
        .put("id", "bk-mobile-" + palette.hashCode().toUInt().toString(16))
        .put("name", "BetterKuGou 移动配色")
        .put("version", "1.0.0")
        .put("base", if (palette.dark) "dark" else "light")
        .apply { palette.wallpaperOpacity?.let { put("wallpaperOpacity", it) } }
        .put("tokens", tokens)
        .toString(2)
}

internal data class AppearanceChoice(
    val mode: String = "system",
    val preset: String = "bk",
    val imported: Palette? = null,
    val generated: Palette? = null,
    val identity: PackageIdentity? = null,
    val archived: List<PersonalTheme> = emptyList()
) {
    fun custom(id: String = preset): Palette? = when (id) {
        "imported" -> imported
        "wallpaper" -> generated
        else -> null
    }

    fun applying(preview: ThemePreview): AppearanceChoice = activate(preview.personal())

    val hasPersonal get() = generated != null || imported != null || archived.isNotEmpty()

    fun defaults(clearPersonal: Boolean) =
        if (clearPersonal) AppearanceChoice() else copy(mode = "system", preset = "bk")

    fun resolved(systemDark: Boolean, accent: Int? = null, wallpaper: Boolean = false): Palette {
        val dark = mode == "dark" || mode == "system" && systemDark
        custom()?.takeIf { it.dark == dark }?.let { return it }
        if (preset == "cover" && accent != null) return coverPalette(dark, accent, wallpaper)
        return palette(dark, preset)
    }

    fun encode(): String = JSONObject().put("mode", mode).put("preset", preset)
        .apply {
            imported?.let { put("package", exportTheme(it)) }
            generated?.let { put("generated", exportTheme(it)) }
            writePersonalThemes(this@AppearanceChoice)
        }.toString()
}

internal fun decodeAppearance(raw: String, activeOnly: Boolean = false): AppearanceChoice {
    val json = JSONObject(raw)
    // Ignore only the damaged snapshot. Keep the other palette, mode and existing disk file.
    fun restored(key: String) = (json.opt(key) as? String)?.let {
        try { readThemePackage(it, restoring = true).palette }
        catch (_: JSONException) { null }
        catch (_: IllegalArgumentException) { null }
    }
    val imported = restored("package")
    val generated = restored("generated")
    return AppearanceChoice(
        json.optString("mode").takeIf { it in modes } ?: "system",
        json.optString("preset").takeIf {
            it in presets || it == "imported" && imported != null || it == "wallpaper" && generated != null
        } ?: "bk", imported, generated, if (imported != null) json.themeIdentity() else null
    ).let { if (activeOnly) it else it.restorePersonalThemes(json) }
}

internal fun readAppearance(): AppearanceChoice {
    return try {
        Catalog.prefs.getString(APPEARANCE, null)?.let { decodeAppearance(it, activeOnly = true) } ?: AppearanceChoice()
    } catch (e: Exception) {
        Log.w("Appearance", "invalid saved theme: " + e.javaClass.simpleName)
        AppearanceChoice()
    }
}

internal val LocalPalette = staticCompositionLocalOf<Palette> { error("BKTheme required") }
internal val LocalCoverTinted = staticCompositionLocalOf { false }

/** Resolve system night mode on configuration changes without overriding a manual choice. */
@Composable
internal fun BKTheme(window: WindowAppearance, content: @Composable () -> Unit) {
    val choice = window.choice
    val background = rememberAppBackground(window.background)
    val panelAlpha = background.panelAlpha
    val dark = isSystemInDarkTheme()
    val accent = rememberCoverAccent(choice.preset == "cover")
    val wallpaper = background.image != null && (background.selected?.imageOpacity ?: 0) > 0
    val colors = remember(choice, dark, accent, wallpaper) { choice.resolved(dark, accent, wallpaper) }
    CompositionLocalProvider(LocalAppBackground provides background, LocalCoverTinted provides (accent != null)) {
        AppPalette(colors, panelAlpha, content)
    }
}

/** Install only the supported visual values. No preferences, document or media access here. */
@Composable
internal fun AppPalette(colors: Palette, panelAlpha: Float, content: @Composable () -> Unit) {
    val scheme = remember(colors, panelAlpha) {
        val main = colors["primary"]
        val surface = colors["background-light"]
        val base = colors["background"]
        val foreground = colors["text"]
        val tint = lerp(surface, main, if (colors.dark) .28f else .14f)
        val defaults = if (colors.dark) darkColorScheme() else lightColorScheme()
        defaults.copy(
            primary = main, onPrimary = colors["on-primary"], primaryContainer = tint, onPrimaryContainer = foreground,
            secondary = main, onSecondary = colors["on-primary"], secondaryContainer = tint, onSecondaryContainer = foreground,
            background = base, onBackground = foreground, surface = surface.copy(alpha = panelAlpha), onSurface = foreground,
            surfaceVariant = colors["background-lighter"], onSurfaceVariant = colors["text-secondary"],
            surfaceTint = main, surfaceContainer = surface, surfaceContainerLow = surface,
            surfaceContainerLowest = base, surfaceContainerHigh = colors["background-lighter"],
            surfaceContainerHighest = colors["background-lighter"], outline = colors["text-secondary"],
            outlineVariant = colors["border"], error = colors["error"]
        )
    }
    val typography = remember(colors.style) { colors.style.typography() }
    val shapes = remember(colors.style) { colors.style.shapes() }
    val ink = remember(colors) { colors.lyricInk() }
    CompositionLocalProvider(LocalPalette provides colors, LocalDesktopStyle provides colors.style,
        LocalLyricInk provides ink) {
        MaterialTheme(colorScheme = scheme, typography = typography, shapes = shapes) {
            ButtonFeedback(content)
        }
    }
}

private fun InputStream.readTheme(): ThemePreview {
    val buffer = ByteArray(MAX_BYTES + 1)
    var length = 0
    while (length < buffer.size) {
        val read = read(buffer, length, buffer.size - length)
        if (read <= 0) break
        length += read
    }
    require(length <= MAX_BYTES) { "主题文件不能超过 128 KB" }
    return parseTheme(String(buffer, 0, length, Charsets.UTF_8))
}

@Composable
internal fun Swatch(color: Color) {
    Box(Modifier.size(18.dp).background(color, CircleShape))
}

/** A non-interactive sample. No queue, player state, media or document is needed to render it. */
@Composable
private fun PlaybackSample(colors: Palette, ink: ControlInk?, showHover: Boolean) {
    val base = ink?.background ?: colors["background"]
    val fill = ink?.progress ?: colors["primary"]
    val control = ink?.control ?: colors["text"]
    val rail = ink?.track ?: control.copy(.12f)
    val glyph = ink?.playIcon ?: colors["on-primary"]
    val type = remember(colors.style) { colors.style.typography() }
    Column(Modifier.fillMaxWidth().background(base, MaterialTheme.shapes.medium).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("全屏播放", color = ink?.title ?: colors["text"], style = type.titleMedium)
                Text("歌手 · 音质", color = ink?.secondary ?: colors["text-secondary"], style = type.bodySmall)
            }
            PageIcon(Icons.Default.Favorite, "已喜欢示例", tint = ink?.favorite ?: colors["error"])
        }
        Canvas(Modifier.fillMaxWidth().height(16.dp)) {
            val start = Offset(6.dp.toPx().coerceAtMost(center.x), center.y)
            val end = Offset(size.width - start.x, center.y)
            val thumb = start + (end - start) * .4f
            drawLine(rail, start, end, 3.dp.toPx(), StrokeCap.Round)
            drawLine(fill, start, thumb, 4.dp.toPx(), StrokeCap.Round)
            drawCircle(base, 7.dp.toPx(), thumb)
            drawCircle(fill, 5.dp.toPx(), thumb)
        }
        Text("1:12 / 3:00", color = ink?.muted ?: colors["text-secondary"], style = type.labelSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            PageIcon(painterResource(R.drawable.bk_previous), null, tint = control)
            PageIcon(painterResource(R.drawable.bk_play), null,
                Modifier.background(fill, CircleShape).padding(6.dp), tint = glyph)
            PageIcon(painterResource(R.drawable.bk_next), null, tint = control)
        }
        if (showHover) Text("悬停或按下", Modifier.align(Alignment.CenterHorizontally)
            .background(ink?.playHover ?: fill, MaterialTheme.shapes.small).padding(horizontal = 6.dp, vertical = 2.dp),
            color = glyph, style = type.labelSmall)
    }
}

@Composable
internal fun PreviewCard(colors: Palette, label: String, other: Palette) {
    val style = colors.style
    val showSidebar = "sidebar-radius" in style.sizes || "sidebar-radius" in other.style.sizes
    val inset = style.space("md", 12)
    val typography = remember(style) { style.typography() }
    val shape = remember(style) { style.shapes().medium }
    Column(Modifier.fillMaxWidth().themeFade(colors).background(colors["background"], shape)
        .padding(start = inset, top = inset, end = inset, bottom = style.sizes["spacing-xl"]?.dp ?: inset),
        verticalArrangement = Arrangement.spacedBy(style.space("xs", 4))) {
        Text(label, color = colors["text-secondary"], style = typography.labelMedium)
        if (style.sizes["font-size-2xl"] != other.style.sizes["font-size-2xl"]) {
            Text("首页", Modifier.fillMaxWidth(), color = colors["text"],
                style = typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                fontSize = style.fontSize("2xl", 30), lineHeight = style.lineHeight("2xl", 42))
        }
        // Use the same geometry as the navigation items, even when previewing on a narrow phone.
        val panel = if (showSidebar) Modifier.fillMaxWidth()
            .background(colors["background-lighter"], style.sidebar(32))
            .padding(horizontal = 8.dp, vertical = 10.dp) else Modifier
        Column(panel, verticalArrangement = Arrangement.spacedBy(style.space("sm", 8))) {
            Text("发现音乐", Modifier.background(colors["primary"], style.pill(22))
                .padding(horizontal = 12.dp, vertical = 6.dp), color = colors["on-primary"],
                style = typography.titleMedium)
            if (showSidebar) Text("宽屏侧栏", color = colors["text"], style = typography.labelLarge)
        }
        if (style.sizes["font-size-xl"] != other.style.sizes["font-size-xl"]) {
            Text("最近常听", Modifier.fillMaxWidth().padding(top = style.sizes["spacing-lg"]?.dp ?: style.space("md", 22)),
                color = colors["text"], style = typography.headlineSmall, fontWeight = FontWeight.Medium,
                fontSize = style.fontSize("xl", 21), lineHeight = style.lineHeight("xl", 32))
        }
        Text("BetterKuGou  ·  " + colors.colors.getValue("primary").hexColor(), color = colors["text"],
            style = typography.bodyMedium)
        if ((colors.lyrics.keys + other.lyrics.keys).any { it in playerColorFields }) {
            PlaybackSample(colors, remember(colors) { colors.controlInk() },
                "play-hover" in colors.lyrics || "play-hover" in other.lyrics)
        }
        if ((colors.lyrics.keys + other.lyrics.keys).any { it !in playerColorFields }) {
            val ink = remember(colors) { colors.lyricInk() }
            val text = colors["text"]
            Column(Modifier.fillMaxWidth().background(ink?.background ?: colors["background"], shape)
                .padding(vertical = 4.dp)) {
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(color = ink?.accent ?: colors["primary"])) { append("已唱") }
                    withStyle(SpanStyle(color = ink?.pending ?: text.copy(alpha = .62f))) { append(" · 待唱") }
                }, style = typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("翻译与音译", color = ink?.translation ?: text, style = typography.bodyMedium)
                Text("其他歌词行", color = ink?.line ?: text.copy(alpha = .68f), style = typography.titleMedium)
            }
        }
    }
}

@Composable
private fun ThemeChanges(current: Palette, proposed: ThemePreview, picture: BackgroundPreview?) {
    val sample = proposed.palette
    if (proposed.generated) {
        Text("按背景图明暗选择基色。应用后可在“背景取色”切回，换图不会自动改色。")
    } else Text("匹配 ${proposed.mapped} 项，跳过 ${proposed.ignored} 项。")
    ThemeColorChanges(current, proposed)
    if (current.wallpaperOpacity != null || sample.wallpaperOpacity != null) {
        Text("主题默认图片不透明度 · ${current.defaultImageAlpha().opacityLabel()} → ${sample.defaultImageAlpha().opacityLabel()}")
        if (picture == null) Text("选择自选背景后生效，主题包不含图片。")
        else if (picture.choice.overridesTheme) {
            Text("沿用本机手动值 ${picture.choice.imageOpacity}%。可在“调节效果”中恢复跟随主题。")
        } else Text("图片上方保留主题色蒙层，避免文字难以辨认。")
    }
    val changesToPlayer = playerColorFields.keys.filter { sample.lyrics[it] != current.lyrics[it] }
    val added = changesToPlayer.filter { it in sample.lyrics }
    val removed = changesToPlayer.filterNot { it in sample.lyrics }
    fun fields(keys: Collection<String>) = keys.joinToString("、") { playerColorFields.getValue(it) }
    if (added.isNotEmpty()) Text("将更新${fields(added)}的配色。")
    if (removed.isNotEmpty()) Text("将恢复${fields(removed)}的默认配色。")
    val adjusted = remember(sample) { sample.controlInk()?.adjusted.orEmpty() }
    if (adjusted.isNotEmpty()) Text("为保持清晰，已调整${fields(adjusted)}的对比度。")
    if (sample.lyrics.isNotEmpty()) Text("播放页按背景保护对比度，导出保留主题原色和透明度。")
    if (current.lyrics.keys.any { it !in playerColorFields } && sample.lyrics.keys.none { it !in playerColorFields }) {
        Text("播放页歌词将恢复跟随主色。")
    }
    val changes = remember(current.style, sample.style) { sample.style.changesFrom(current.style) }
    if (changes.isNotEmpty()) {
        Text(if (proposed.generated) "样式变化 · 当前 → 应用后" else "样式变化 · 当前 → 导入后",
            style = MaterialTheme.typography.titleSmall)
        Text(changes.joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
        if (current.style.transitionMs != sample.style.transitionMs) {
            Text("过渡时间用于封面、预览与播放背景。", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (!proposed.generated) Text("仅应用支持的视觉参数。字体使用系统替代，桌面 CSS、窗口设置、本机字体与图片不会导入。",
        style = MaterialTheme.typography.bodySmall)
    else Text("主题仅保存配色与默认图片不透明度，不含图片或路径。", style = MaterialTheme.typography.bodySmall)
}

/** Compare complete palettes without changing the app or persisting any document data.
 * The dialog owns its actions separately so the two examples can scroll at large font scales.
 */
@Composable
internal fun ThemePreviewContent(
    current: Palette, proposed: ThemePreview, replacing: Boolean, message: String?,
    picture: BackgroundPreview? = null
) {
    val after = if (proposed.generated) "应用后" else "导入后"
    val sample = proposed.palette
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PreviewCard(current, "当前", sample)
        if (picture != null) BackgroundSample(picture.choice, picture.image, current, LocalCoverTinted.current)
        PreviewCard(sample, if (sample.dark) "$after · 深色" else "$after · 浅色", current)
        if (picture != null) BackgroundSample(picture.choice, picture.image, sample)
        ThemeChanges(current, proposed, picture)
        if (replacing) Text(if (proposed.generated) "此配色已保存，将直接切换。" else "主题 ID 相同，应用后将更新原主题。")
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** Reset the active appearance without silently deleting saved palettes or the source file. */
@Composable
internal fun ResetAppearanceContent(hasImage: Boolean, hasPersonal: Boolean, clear: Boolean, setClear: (Boolean) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("恢复经典蓝并跟随系统明暗。")
        if (hasImage) Text("同时移除主界面背景及其效果，保留原文件和播放页独立图片。跟随主界面的播放背景将暂用柔和光晕。")
        if (hasPersonal) {
            Text("默认保留已导入的主题和生成的配色，之后可以切回。")
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(clear, role = Role.Checkbox, onValueChange = setClear),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(clear, null)
                Text("同时清除已保存的个人主题", Modifier.padding(start = 8.dp))
            }
            if (clear) Text("清除后，未导出的个人主题无法找回。", color = MaterialTheme.colorScheme.error)
        }
    }
}

/** The system picker grants access only to the file chosen by the user. A preview precedes every import. */
@Composable
fun Appearance(onChange: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val resolver = context.contentResolver
    val background = LocalAppBackground.current
    val scope = rememberCoroutineScope()
    var choice by remember { mutableStateOf(AppearanceChoice()) }
    var loaded by remember { mutableStateOf(false) }
    var expected by remember { mutableStateOf<String?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var discardCorrupt by remember { mutableStateOf(false) }
    var library by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var sharing by rememberSaveable { mutableStateOf<String?>(null) }
    var preview by rememberSaveable(stateSaver = themePreviewSaver) { mutableStateOf<ThemePreview?>(null) }
    var confirmingReset by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf<AppearanceChoice?>(null) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun runTask(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Appearance", "theme operation failed: " + e.javaClass.simpleName)
                message = when (e) {
                    is JSONException -> "主题 JSON 格式无效"
                    is IllegalArgumentException -> if (e.javaClass == IllegalArgumentException::class.java &&
                        e.message?.startsWith("主题") == true) e.message else "主题格式不支持，请检查配色和文件内容"
                    else -> "无法读写主题，请检查文件权限与存储空间"
                }
            } finally {
                busy = false
            }
        }
    }

    suspend fun loadLibrary() {
        loadFailed = false
        try {
            val raw = withContext(Dispatchers.IO) { Catalog.prefs.getString(APPEARANCE, null) }
            expected = raw
            choice = withContext(Dispatchers.Default) { raw?.let { decodeAppearance(it) } ?: AppearanceChoice() }
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Appearance", "library load failed: " + e.javaClass.simpleName)
            loadFailed = true
        }
    }
    // A recreated activity can receive a picker result before its first frame. Reading saved
    // settings must not consume the same busy slot as that one-shot result.
    LaunchedEffect(Unit) { loadLibrary() }

    fun save(next: AppearanceChoice, reset: Boolean = false) = runTask {
        // Retrying a simple chip is safe. All edits and removals need their own confirmation again.
        retry = next.takeUnless { reset || preview != null || library || editing != null || !loaded }
        withContext(NonCancellable) {
            appearanceWriteLock.withLock {
                val prefs = Catalog.prefs
                val old = prefs.getString(APPEARANCE, null)
                if (old != expected) {
                    loaded = false
                    retry = null
                    confirmingReset = false
                    discardCorrupt = false
                    library = false
                    editing = null
                    preview = null
                    loadLibrary()
                    message = "其他窗口已更新外观，已重新载入，请重新选择"
                    onChange()
                    return@withLock
                }
                val saved = if (reset) {
                    background.apply(context, null, resetTheme = next)
                    true
                } else withContext(Dispatchers.IO) {
                    val ok = prefs.commitChecked { putString(APPEARANCE, next.encode()) }
                    if (!ok && !prefs.commitChecked { putString(APPEARANCE, old) }) Log.w("Appearance", "rollback failed")
                    ok
                }
                if (saved) {
                    expected = prefs.getString(APPEARANCE, null)
                    choice = next
                    loaded = true
                    loadFailed = false
                    discardCorrupt = false
                    preview = null
                    confirmingReset = false
                    library = false
                    editing = null
                    retry = null
                    onChange()
                } else message = "外观保存失败，请重试"
            }
        }
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runTask {
            preview = withContext(Dispatchers.IO) {
                resolver.openInputStream(uri)?.use { it.readTheme() } ?: error("文件不可读")
            }
        }
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val source = exporting
        exporting = null
        if (uri != null && source != null) runTask {
            withContext(Dispatchers.IO) {
                resolver.openOutputStream(uri, "wt")?.use { it.write(source.toByteArray()) } ?: error("无法保存文件")
            }
            message = "主题已导出"
        }
    }
    val effective = LocalPalette.current
    if (!loaded) {
        Text(if (loadFailed) "无法读取外观设置，原数据已保留。" else "正在载入外观与主题…")
        message?.let { Text(it) }
        if (loadFailed && !busy) {
            TextButton({ runTask { loadLibrary() } }) { Text("重试读取外观") }
            if (expected != null) TextButton({ discardCorrupt = true }) { Text("重置损坏的主题库") }
        }
        if (discardCorrupt) PaneAlertDialog(
            onDismissRequest = { if (!busy) discardCorrupt = false },
            warning = true,
            title = { Text("重置主题库") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("清除无法读取的主题库，恢复经典蓝并跟随系统。已保存的个人主题将丢失，保留自选背景和原文件。")
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton({ save(AppearanceChoice()) }, enabled = !busy) { Text("确认清除") }
            },
            dismissButton = { TextButton({ discardCorrupt = false }, enabled = !busy) { Text("取消") } }
        )
        return
    }
    val themes = remember(choice) { choice.personalThemes }
    val picture = background.image?.let { image -> background.selected?.let { BackgroundPreview(it, image) } }
    val style = effective.style
    val chip = if ("radius-full" in style.sizes) style.pill(22) else MaterialTheme.shapes.small
    Column(Modifier.padding(bottom = style.space("xl", 0)),
        verticalArrangement = Arrangement.spacedBy(style.space("xs", 4))) {
        Text("外观与主题", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(style.space("sm", 8))) {
            for ((id, label) in modes) {
                FilterChip(choice.mode == id, { save(choice.copy(mode = id)) }, { Text(label) }, enabled = !busy, shape = chip)
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(style.space("sm", 8))) {
            val names = buildMap {
                putAll(presets)
                if (choice.imported != null) put("imported", choice.identity?.name ?: "已导入")
                if (choice.generated != null) put("wallpaper", "背景取色")
            }
            for ((id, name) in names) {
                val custom = choice.custom(id)
                val sample = custom ?: if (id == "cover" && choice.preset == id) effective else palette(effective.dark, id)
                FilterChip(
                    selected = choice.preset == id && sample.dark == effective.dark,
                    enabled = !busy,
                    shape = chip,
                    onClick = {
                        val mode = if (custom == null) choice.mode else if (custom.dark) "dark" else "light"
                        save(choice.copy(preset = id, mode = mode))
                    },
                    leadingIcon = { Swatch(sample["primary"]) },
                    label = { Text(name) }
                )
            }
        }
        if (choice.preset == "cover") {
            val active = effective.colors != palette(effective.dark).colors
            Text(if (active) "跟随当前歌曲封面。导出仅包含此刻的配色。"
                else "暂用经典蓝。当前歌曲的封面可用且色彩明显时自动取色。",
                style = MaterialTheme.typography.bodySmall)
        } else if (choice.custom()?.let { it.dark != effective.dark } == true) {
            Text("个人主题与当前明暗模式不同，暂用经典蓝。", style = MaterialTheme.typography.bodySmall)
        } else if (effective.wallpaperOpacity != null) {
            val manual = picture?.choice?.takeIf { it.overridesTheme }
            val hint = if (manual == null) "" else "，本机手动值为 ${manual.imageOpacity}%"
            Text("主题默认图片不透明度为 ${effective.defaultImageAlpha().opacityLabel()}$hint。",
                style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.padding(top = style.space("lg", 0)).horizontalScroll(rememberScrollState())) {
            TextButton({ message = null; library = true }, enabled = !busy) { Text("个人主题库 (${themes.size})") }
            TextButton({
                if (themes.size >= THEME_LIMIT) message = THEME_LIMIT_HINT
                else { message = null; editing = exportTheme(effective) }
            }, enabled = !busy) { Text("调整主题") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({ open.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }, enabled = !busy) {
                Text("导入主题")
            }
            TextButton({ sharing = exportTheme(effective) }, enabled = !busy) { Text("导出主题") }
            TextButton({ message = null; confirmingReset = true }, enabled = !busy && !background.busy) { Text("恢复默认") }
        }
        if (library) ThemeLibraryDialog(choice, busy, message, { library = false; message = null }) { save(it) }
        editing?.let { snapshot ->
            val base = remember(snapshot) { readThemePackage(snapshot, restoring = true).palette }
            ThemeEditor(base, busy, message, { editing = null; message = null }) {
                if (themes.size >= THEME_LIMIT && themes.none(it::matches)) message = THEME_LIMIT_HINT
                else save(choice.activate(it))
            }
        }
        sharing?.let { snapshot ->
            val base = remember(snapshot) { readThemePackage(snapshot, restoring = true).palette }
            ExportThemeDialog(base, { sharing = null }) { source ->
                sharing = null
                exporting = source
                create.launch("mobile.bk-theme.json")
            }
        }
        if (confirmingReset) {
            var clear by remember { mutableStateOf(false) }
            PaneAlertDialog(
                onDismissRequest = { if (!busy) confirmingReset = false },
                title = { Text("恢复默认外观") },
                text = {
                    Column {
                        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        ResetAppearanceContent(background.selected != null, choice.hasPersonal, clear) {
                            if (!busy) clear = it
                        }
                    }
                },
                confirmButton = {
                    TextButton({ save(choice.defaults(clear), reset = true) }, enabled = !busy && !background.busy) {
                        Text("确认恢复")
                    }
                },
                dismissButton = { TextButton({ confirmingReset = false }, enabled = !busy) { Text("取消") } }
            )
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        retry?.let { pending ->
            if (!busy && preview == null) {
                TextButton({ save(pending) }, enabled = !background.busy) { Text("重试保存") }
            }
        }
        BackgroundSettings(enabled = !busy, onChange = onChange)
        if (picture != null) {
            TextButton({
                runTask {
                    val candidate = picture.image.backgroundTheme()
                    when {
                        background.image !== picture.image -> message = "图片已变更，请重新选择"
                        candidate == null -> message = "图片中没有可取色的区域，请更换图片"
                        else -> preview = candidate
                    }
                }
            }, enabled = !busy && !background.busy) { Text("从背景图生成主题") }
        }

        preview?.let { proposed ->
            val entry = proposed.personal()
            val previous = themes.firstOrNull(entry::matches)
            val full = previous == null && themes.size >= THEME_LIMIT
            val warning = when {
                full -> THEME_LIMIT_HINT
                previous == null -> null
                entry.generated -> "此配色已保存，将直接切换。"
                else -> "主题 ID 相同，应用将更新「${previous.label}」。"
            }
            PaneAlertDialog(
                onDismissRequest = { if (!busy) { preview = null; retry = null } },
                title = {
                    Column {
                        Text(proposed.name, maxLines = 2)
                        warning?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                },
                text = { ThemePreviewContent(effective, proposed, previous != null, message, picture) },
                confirmButton = {
                    TextButton({ save(choice.activate(entry)) }, enabled = !busy && !full) {
                        Text(if (previous != null && !entry.generated) "更新并应用" else "应用主题")
                    }
                },
                dismissButton = { TextButton({ preview = null; retry = null }, enabled = !busy) { Text("取消") } }
            )
        }
    }
}
