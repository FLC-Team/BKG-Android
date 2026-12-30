package cn.flc.bk.lyrics

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.flc.bk.IconButton
import cn.flc.bk.TextButton
import cn.flc.bk.ActionSheet
import cn.flc.bk.MenuAction
import cn.flc.bk.MenuCard
import cn.flc.bk.MenuRow
import cn.flc.bk.PageIcon
import cn.flc.bk.SettingsIcons
import cn.flc.bk.hexColor

/** Partial keyboard input is a draft, never a persisted override. Preview invalid
 * fields with the preset until the complete RGB triplet has been entered.
 */
internal data class FloatingInkFields(
    val active: String = "", val pending: String = "", val secondary: String = ""
) {
    constructor(value: FloatingOptions) : this(value.activeColor, value.textColor, value.translationColor)

    val valid = validFloatingColor(active) && validFloatingColor(pending) && validFloatingColor(secondary)

    fun preview(value: FloatingOptions) = value.copy(
        activeColor = active.takeIf(::validFloatingColor).orEmpty(),
        textColor = pending.takeIf(::validFloatingColor).orEmpty(),
        translationColor = secondary.takeIf(::validFloatingColor).orEmpty()
    )

    companion object {
        val saver = listSaver<FloatingInkFields, String>(
            save = { listOf(it.active, it.pending, it.secondary) },
            restore = { FloatingInkFields(it[0], it[1], it[2]) }
        )
    }
}

private val quickColors = linkedMapOf(
    "金黄" to 0xffffd55c.toInt(), "薄荷绿" to 0xff75f1c8.toInt(), "浅粉" to 0xffffa9c8.toInt(),
    "天蓝" to 0xff63d8ff.toInt(), "浅紫" to 0xffd0bbff.toInt(), "白色" to -1
)

@Composable
private fun ColorDot(color: Int) {
    Box(Modifier.size(20.dp).background(Color(color), CircleShape)
        .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
}

/** Mark the draft color, even if contrast correction changed the rendered preview. */
@Composable
private fun FloatingColorMenu(name: String, raw: String, color: Int, busy: Boolean, update: (String) -> Unit) {
    var expanded by remember(busy) { mutableStateOf(false) }
    Box {
        IconButton({ expanded = true }, Modifier.size(48.dp).semantics { contentDescription = "选择$name" },
            enabled = !busy) { ColorDot(color) }
        if (expanded && !busy) ActionSheet("选择$name", { expanded = false }) {
            MenuCard {
                MenuRow(MenuAction("使用预设", SettingsIcons.appearance, checked = raw.isEmpty()) {
                    expanded = false
                    update("")
                })
                quickColors.forEach { (label, rgb) ->
                    val hex = rgb.hexColor().uppercase()
                    MenuRow(MenuAction(label, SettingsIcons.appearance, checked = raw.equals(hex, ignoreCase = true)) {
                        expanded = false
                        update(hex)
                    }, leading = { ColorDot(rgb) })
                }
            }
        }
    }
}

/** Show the real rendered color, but retain the original input for future palette changes. */
@Composable
internal fun FloatingColorField(
    name: String, raw: String, color: Int, ink: FloatingInk?, busy: Boolean, update: (String) -> Unit
) {
    val valid = validFloatingColor(raw)
    val hex = color.hexColor().uppercase()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        // Narrow fields still offer "使用预设" via the swatch. Reserve room for seven characters.
        val roomForClear = maxWidth >= 116.dp + with(LocalDensity.current) { 90.sp.toDp() }
        OutlinedTextField(
            raw, { update(it.take(32)) }, Modifier.fillMaxWidth(),
            singleLine = true, enabled = !busy, isError = !valid, label = { Text(name) },
            placeholder = { Text(hex) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii,
                imeAction = if (ink == null || name == FLOATING_SECONDARY) ImeAction.Done else ImeAction.Next),
            leadingIcon = { FloatingColorMenu(name, raw, color, busy, update) },
            trailingIcon = if (raw.isEmpty() || !roomForClear) null else ({
                IconButton({ update("") }, enabled = !busy) { PageIcon(Icons.Default.Clear, "清空$name") }
            })
        )
    }
    when {
        !valid -> Text("请输入 #RRGGBB 或留空", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error)
        ink != null && name in ink.adjusted -> Text("为保持文字清晰，实际显示 $hex",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun FloatingInkEditor(
    fields: FloatingInkFields, ink: FloatingInk, busy: Boolean, edit: (FloatingInkFields) -> Unit
) {
    // A separately recreated dialog may recover the outer draft before its disclosure state.
    var expanded by rememberSaveable { mutableStateOf(!fields.valid) }
    TextButton({ expanded = !expanded }, enabled = !busy && fields.valid) {
        Text(if (expanded || !fields.valid) "收起文字颜色" else "自定义文字颜色")
    }
    if (!expanded && fields.valid) {
        if (ink.adjusted.isNotEmpty()) Text("为便于辨认，已调整" + ink.adjusted.joinToString("、"),
            style = MaterialTheme.typography.bodySmall)
        return
    }
    Text("点圆点选色，也可输入 #RRGGBB。留空使用预设。第二行包括翻译、音译和下一句。",
        style = MaterialTheme.typography.bodySmall)
    FloatingColorField(FLOATING_ACTIVE, fields.active, ink.active, ink, busy) { edit(fields.copy(active = it)) }
    FloatingColorField(FLOATING_PENDING, fields.pending, ink.pending, ink, busy) { edit(fields.copy(pending = it)) }
    FloatingColorField(FLOATING_SECONDARY, fields.secondary, ink.secondary, ink, busy) { edit(fields.copy(secondary = it)) }
    TextButton({ edit(FloatingInkFields()) }, enabled = !busy && fields != FloatingInkFields()) {
        Text("恢复预设文字色")
    }
}
