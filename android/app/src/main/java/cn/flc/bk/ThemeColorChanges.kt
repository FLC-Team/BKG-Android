package cn.flc.bk

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

private val lyricColorLabels = mapOf(
    "accent" to "已唱歌词", "pending" to "待唱歌词", "line" to "其他歌词行", "translation" to "翻译与音译"
)

internal data class ThemeColorChange(val group: String, val label: String, val before: Int?, val after: Int?)

/** Compare the same snapshots used by the two preview cards. App colors are always opaque RGB.
 * In the player a removed ARGB override restores a live default, not a fixed replacement color.
 */
internal fun themeColorChanges(current: Palette, sample: Palette): List<ThemeColorChange> = buildList {
    fun addChanges(group: String, labels: Map<String, String>, read: Palette.(String) -> Int?) {
        for ((key, label) in labels) {
            val before = current.read(key)
            val after = sample.read(key)
            if (before != after) add(ThemeColorChange(group, label, before, after))
        }
    }
    addChanges("界面", colorLabels) { colors.getValue(it) or 0xff000000.toInt() }
    addChanges("全屏播放", playerColorFields) { lyrics[it] }
    addChanges("歌词", lyricColorLabels) { lyrics[it] }
}

/** Desktop color notation places the alpha byte last. */
internal fun Int?.themeColorLabel(): String {
    if (this == null) return "跟随默认"
    val alpha = this ushr 24
    return hexColor() + if (alpha == 255) "" else alpha.toString(16).padStart(2, '0')
}

@Composable
private fun ColorValue(label: String, value: Int?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (value != null) {
            val edge = MaterialTheme.colorScheme.onSurface.copy(alpha = .5f)
            Canvas(Modifier.size(18.dp).border(1.dp, edge)) {
                if (value ushr 24 != 255) {
                    val tile = Size(center.x, center.y)
                    drawRect(Color.White)
                    drawRect(Color.Gray, Offset.Zero, tile)
                    drawRect(Color.Gray, center, tile)
                }
                drawRect(Color(value))
            }
        }
        Text("$label ${value.themeColorLabel()}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
    }
}

/** Keep the comparison within the preview's single scroll area, including at large font scales. */
@Composable
internal fun ThemeColorChanges(current: Palette, proposed: ThemePreview) {
    val changes = remember(current, proposed.palette) { themeColorChanges(current, proposed.palette) }
    proposed.originalOnPrimary?.let { original ->
        val actual = proposed.palette.colors.getValue("on-primary")
        Text("为保持清晰，已将主色上的文字从 ${original.hexColor()} 调整为 ${actual.hexColor()}。",
            style = MaterialTheme.typography.bodySmall)
    }
    if (changes.isEmpty()) {
        Text("配色无变化", style = MaterialTheme.typography.bodySmall)
        return
    }
    var expanded by rememberSaveable(proposed) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).background(colors.primary.copy(alpha = .065f))
        .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
        .clickable(role = Role.Button) { expanded = !expanded }
        .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("配色变化 · ${changes.size} 项", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        PageIcon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null)
    }
    if (!expanded) return
    val after = if (proposed.generated) "应用后" else "导入后"
    if (changes.any { it.group != "界面" }) {
        Text("播放页列出主题色值，8 位色值的末两位表示不透明度。实际显示会按背景保护对比度。",
            style = MaterialTheme.typography.bodySmall)
    }
    for (change in changes) {
        Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${change.group} · ${change.label}", style = MaterialTheme.typography.labelLarge)
            // Give both values the full line. A wrapped second swatch must not inherit the
            // first value's remaining width, particularly with long alpha codes in large type.
            ColorValue("当前", change.before)
            ColorValue(after, change.after)
        }
    }
}
