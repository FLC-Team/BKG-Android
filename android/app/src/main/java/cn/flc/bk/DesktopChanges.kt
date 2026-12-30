package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Both PC and Android previews show stored switch values. Explain any dormant choice
 * only when the selected changes affect the floating lyric transition.
 */
internal fun DevicePreferences.floatingMotionNotice(previous: DevicePreferences): String? = when {
    floatingEfficientMode == previous.floatingEfficientMode &&
        floatingTransitionEnabled == previous.floatingTransitionEnabled &&
        floatingTransitionBlur == previous.floatingTransitionBlur -> null
    floatingEfficientMode && floatingTransitionEnabled ->
        "悬浮歌词节能模式会暂停换句动画和模糊效果，两项偏好仍会保存。"
    !floatingTransitionEnabled && floatingTransitionBlur ->
        "换句模糊效果会随换句动画暂停，偏好仍会保存。"
    else -> null
}

/** Compare each group against the local values even when unchecked. This keeps the
 * choices and their scroll anchors stable. Only Android labels and vetted values are shown.
 */
@Composable
internal fun DesktopChanges(
    previous: DevicePreferences, imported: DevicePreferences,
    selected: Set<DesktopGroup>, enabled: Boolean, notes: List<String>,
    onSelection: (Set<DesktopGroup>) -> Unit
) {
    val changes = remember(previous, imported) {
        val current = previous.displayValues()
        DesktopGroup.entries.associateWith { group ->
            previous.withDesktopGroups(imported, setOf(group)).displayValues().mapNotNull { (name, value) ->
                val before = current.getValue(name)
                if (value == before) null else "$name  $before → $value"
            }
        }
    }
    val count = changes.filterKeys { it in selected }.values.sumOf { it.size }
    Text(if (previous == imported) "本机已使用相同的可迁移设置。" else "已选 $count 项变更，可按组取消。")
    Text("仅迁移下列差异。文件路径、窗口位置、账号、隐私授权和桌面专用选项不导入，也不会开启悬浮窗。",
        style = MaterialTheme.typography.bodySmall)
    Text("悬浮高亮方式选“跟随通用”时沿用应用内逐字设置。翻译、音译、简繁显示、歌词分割和显示脏词与播放页共用。已开启的悬浮窗会立即更新，可能重新显示歌词。",
        style = MaterialTheme.typography.bodySmall)
    for ((group, rows) in changes) {
        if (rows.isEmpty()) continue
        val checked = group in selected
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, enabled, Role.Checkbox) { include ->
                onSelection(if (include) selected + group else selected - group)
            }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            Text("${group.label} · ${rows.size} 项", Modifier.padding(start = 12.dp),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        }
        for (line in rows) Text(line, style = MaterialTheme.typography.bodyMedium,
            color = if (checked) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    for (note in notes) Text(note, style = MaterialTheme.typography.bodySmall)
}
