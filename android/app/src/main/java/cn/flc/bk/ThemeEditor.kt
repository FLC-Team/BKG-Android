package cn.flc.bk

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlin.math.roundToInt
import org.json.JSONObject

private val styleSaver = Saver<DesktopStyle, String>(
    save = { style -> JSONObject().also(style::appendTo).toString() },
    restore = { desktopStyle(JSONObject(it)) }
)

internal val colorLabels = mapOf(
    "primary" to "主色", "on-primary" to "主色上的文字", "background" to "背景",
    "background-light" to "卡片", "background-lighter" to "浮层", "text" to "正文",
    "text-secondary" to "辅助文字", "border" to "分隔线", "error" to "错误提示"
)

/** Run edits through the import rules too. Keep invalid input in the draft, never in the live theme. */
internal fun editedPalette(base: Palette, fields: Map<String, String>, style: DesktopStyle): Palette {
    val colors = base.colors.mapValues { (key, previous) ->
        val value = fields[key] ?: return@mapValues previous
        requireNotNull(parseColorToken(value)) { "请为${colorLabels[key]}填写颜色，例如 #3865AF" }
    }
    return parseTheme(exportTheme(base.copy(colors = colors, style = style))).palette
}

@Composable
private fun EditorChoices(options: Map<String, String>, selected: String, enabled: Boolean, select: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((key, label) in options)
            FilterChip(selected == key, { select(key) }, { Text(label) }, enabled = enabled)
    }
}

@Composable
private fun SizeControl(style: DesktopStyle, enabled: Boolean, change: (DesktopStyle) -> Unit) {
    var key by rememberSaveable { mutableStateOf("radius-md") }
    EditorChoices(sizeFields.mapValues { it.value.label }, key, enabled) { key = it }
    val field = sizeFields.getValue(key)
    val unit = if (key.startsWith("font-size-")) "sp" else "dp"
    val current = style.sizes[key]
    val range = field.range.first.toFloat()..minOf(64, field.range.last).toFloat()
    val value = current?.let { it.toString().removeSuffix(".0") + " " + unit } ?: "跟随默认"
    Text(field.label + " · " + value)
    fun resize(size: Float?) = change(style.copy(
        sizes = if (size == null) style.sizes - key else style.sizes + (key to size)))
    Slider((current ?: (range.start + range.endInclusive) / 2).coerceIn(range),
        { resize(it.roundToInt().toFloat()) }, valueRange = range, enabled = enabled)
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        TextButton({ resize(null) }, enabled = enabled && current != null) { Text("恢复默认值") }
        if (key == "radius-full") TextButton({ resize(9999f) }, enabled = enabled) { Text("全圆角") }
    }
}

/** A copy uses a fresh local identity. Changing an imported theme never overwrites its package. */
@Composable
internal fun ThemeEditor(
    base: Palette, busy: Boolean, message: String?, dismiss: () -> Unit, save: (PersonalTheme) -> Unit
) {
    val id = rememberSaveable { "bk-custom-" + UUID.randomUUID() }
    var name by rememberSaveable { mutableStateOf("我的配色") }
    var fields by rememberSaveable { mutableStateOf(emptyMap<String, String>()) }
    var style by rememberSaveable(stateSaver = styleSaver) { mutableStateOf(base.style) }
    var group by rememberSaveable { mutableStateOf("color") }
    var key by rememberSaveable { mutableStateOf("primary") }
    val displayName = name.themeLabel()
    val result = remember(base, fields, style) {
        try {
            Result.success(editedPalette(base, fields, style))
        } catch (e: IllegalArgumentException) {
            Result.failure(e)
        }
    }
    val sample = result.getOrNull()
    PaneAlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text("调整主题") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(name, { name = it.take(128) }, Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
                    label = { Text("主题名称") }, isError = displayName == null)
                if (displayName == null) Text("请填写 1 至 80 个字符的名称，避免网址或路径。", color = MaterialTheme.colorScheme.error)
                EditorChoices(mapOf("color" to "配色", "size" to "尺寸", "style" to "字体与动效"),
                    group, !busy) { group = it }
                when (group) {
                    "color" -> {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((field, label) in colorLabels) {
                                FilterChip(key == field, { key = field }, { Text(label) }, enabled = !busy,
                                    leadingIcon = { Swatch((sample ?: base)[field]) })
                            }
                        }
                        key(key) {
                            val value = fields[key] ?: base.colors.getValue(key).hexColor()
                            OutlinedTextField(value, { fields = fields + (key to it.take(32)) }, Modifier.fillMaxWidth(),
                                singleLine = true, enabled = !busy, label = { Text(colorLabels.getValue(key)) },
                                isError = parseColorToken(value) == null)
                        }
                        Text("可输入 #RRGGBB。主色上的文字对比度不足时将自动选用黑色或白色。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    "size" -> SizeControl(style, !busy) { style = it }
                    else -> {
                        EditorChoices(mapOf("" to "系统") + families, style.family.orEmpty(), !busy) {
                            style = style.copy(family = it.ifEmpty { null })
                        }
                        Text("过渡时间 · " + (style.transitionMs?.let { "$it ms" } ?: "跟随默认"))
                        Slider((style.transitionMs ?: 200).toFloat(),
                            { style = style.copy(transitionMs = it.roundToInt()) }, enabled = !busy, valueRange = 0f..900f)
                        TextButton({ style = style.copy(transitionMs = null) }, enabled = !busy) { Text("恢复默认时间") }
                    }
                }
                if (sample == null) Text(result.exceptionOrNull()?.message ?: "配色无效",
                    color = MaterialTheme.colorScheme.error)
                else PreviewCard(sample, if (sample.dark) "深色预览" else "浅色预览", base)
                TextButton({ fields = emptyMap(); style = base.style }, enabled = !busy) { Text("撤销全部调整") }
                Text("保存后应用新副本，保留原主题。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton({
                if (sample != null && displayName != null) save(PersonalTheme(sample,
                    identity = PackageIdentity(id, displayName)))
            }, enabled = !busy && sample != null && displayName != null) { Text("另存并应用") }
        },
        dismissButton = { TextButton(dismiss, enabled = !busy) { Text("取消") } }
    )
}
