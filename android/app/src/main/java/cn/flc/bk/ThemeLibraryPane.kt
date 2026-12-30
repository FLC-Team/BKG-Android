package cn.flc.bk

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The preview surface also shows the original ink, so identical titles can be told apart. */
@Composable
internal fun ThemeLibraryContent(
    choice: AppearanceChoice, busy: Boolean, onUse: (PersonalTheme) -> Unit, onRemove: (PersonalTheme) -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    val dark = choice.mode == "dark" || choice.mode == "system" && isSystemInDarkTheme()
    val entries = remember(choice, query) {
        val key = query.trim()
        choice.personalThemes.filter { it.label.contains(key, true) || it.identity?.id?.contains(key, true) == true }
    }
    LazyColumn(Modifier.fillMaxWidth()) {
        item {
            OutlinedTextField(query, { query = it.take(80) }, Modifier.fillMaxWidth(),
                label = { Text("搜索名称或 ID") }, singleLine = true)
            Text("点按配色即可应用，同时切换明暗模式。", Modifier.padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall)
            if (entries.isEmpty()) Text(if (choice.hasPersonal) "没有匹配的主题" else "还没有个人主题")
        }
        items(entries) { theme ->
            val active = choice.current(theme)
            val palette = theme.palette
            val marker = if (!active) "" else if (palette.dark == dark) "使用中 · " else "已选 · "
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 56.dp).clickable(enabled = !busy,
                    onClickLabel = "应用" + theme.label) { onUse(theme) }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(36.dp).background(palette["background"], CircleShape), Alignment.Center) {
                        Box(Modifier.size(22.dp).background(palette["primary"], CircleShape))
                    }
                    Column {
                        Text(theme.label, style = MaterialTheme.typography.titleSmall,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(marker + (if (palette.dark) "深色" else "浅色"),
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                        theme.identity?.let {
                            val id = if (it.id.startsWith("bk-custom-")) "副本 · " + it.id.takeLast(8) else it.id
                            Text(id, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                TextButton({ onRemove(theme) }, enabled = !busy) { Text("移除") }
            }
            HorizontalDivider()
        }
    }
}

@Composable
internal fun ThemeLibraryDialog(
    choice: AppearanceChoice, busy: Boolean, message: String?, dismiss: () -> Unit, save: (AppearanceChoice) -> Unit
) {
    var removing by remember { mutableStateOf<PersonalTheme?>(null) }
    val target = removing
    fun back() {
        if (!busy) {
            if (target == null) dismiss() else removing = null
        }
    }
    PaneAlertDialog(
        onDismissRequest = ::back,
        title = {
            Text(if (target == null) "个人主题库 · ${choice.personalThemes.size}/$THEME_LIMIT" else "移除个人主题")
        },
        text = {
            Column {
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (target != null) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text("确定移除「${target.label}」？移除后无法撤销，手机里的文件不受影响。")
                        if (choice.current(target)) Text("当前主题将切回经典蓝，保留明暗设置。")
                    }
                } else ThemeLibraryContent(choice, busy, { save(choice.activate(it)) }, { removing = it })
            }
        },
        confirmButton = {
            if (target == null) TextButton(::back, enabled = !busy) { Text("关闭") }
            else TextButton({ save(choice.removeTheme(target)) }, enabled = !busy) {
                Text("确认移除", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { if (target != null) TextButton(::back, enabled = !busy) { Text("取消") } }
    )
}

@Composable
internal fun ExportThemeDialog(palette: Palette, dismiss: () -> Unit, export: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("BetterKuGou 移动配色") }
    var author by rememberSaveable { mutableStateOf("") }
    val valid = name.themeLabel() != null && (author.isBlank() || author.themeLabel() != null)
    PaneAlertDialog(
        onDismissRequest = dismiss,
        title = { Text("导出主题") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("文件包含当前配色、支持的样式和下方填写的公开信息，不含背景图片。")
                OutlinedTextField(name, { name = it.take(128) }, label = { Text("主题名称") }, singleLine = true)
                OutlinedTextField(author, { author = it.take(128) }, label = { Text("作者（可选）") }, singleLine = true)
                if (!valid) Text("名称必填。每项最多 80 个字符，请勿填写网址或文件路径。",
                    color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton({ export(exportNamedTheme(palette, name, author)) }, enabled = valid) { Text("选择位置") }
        },
        dismissButton = { TextButton(dismiss) { Text("取消") } }
    )
}
