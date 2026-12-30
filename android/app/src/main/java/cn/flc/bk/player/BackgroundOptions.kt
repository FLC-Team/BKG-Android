package cn.flc.bk.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.flc.bk.OutlinedButton
import cn.flc.bk.TextButton
import cn.flc.bk.PictureImage
import kotlin.math.roundToInt

/** Preview the draft using the player's own colors and textures. Cancel leaves the active scene unchanged. */
@Composable
internal fun BackgroundOptions(
    state: ControlDraft, art: PlayerArtwork, tint: Color, playing: Boolean, reduced: Boolean,
    custom: PictureImage?, choose: () -> Unit
) {
    val draft = state.controls.background
    val enabled = state.enabled
    fun update(next: PlayerBackground) = state.change(state.controls.copy(background = next))
    // A missing overlay must not replace the chosen wallpaper or hide a permission failure.
    val demo = draft.coverBase && art.cover == null
    val sample = rememberSampleCover(demo)
    val scene = rememberPlayerScene(draft, if (demo) sample ?: art else art, custom?.image)
    val theme = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    val independent = state.picture.independent
    val source = when {
        state.picture.damaged -> "独立图片记录损坏"
        independent -> "播放页独立图"
        else -> "跟随主背景"
    }
    val description = when {
        demo -> "，示意封面"
        custom == null -> ""
        custom.image == null -> "，$source，暂用柔和光晕"
        else -> "，$source"
    }
    LaunchedEffect(state.preview, state.notice) {
        if (state.preview != null || state.notice != null) scroll.scrollTo(0)
    }
    Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        state.notice?.let { Text(it, color = theme.error, style = MaterialTheme.typography.bodySmall) }
        Box(Modifier.fillMaxWidth().heightIn(min = 104.dp).clip(MaterialTheme.shapes.large)
            .clearAndSetSemantics { contentDescription = "${playerBackgroundNames[draft.mode]}预览$description" },
            contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize()) { PlayerBackdrop(scene, tint, playing, reduced) }
            Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("当前歌词", style = MaterialTheme.typography.titleLarge, color = scene.colors.primary)
                Text("下一句歌词", style = MaterialTheme.typography.bodyMedium, color = scene.colors.onSurface.copy(.68f))
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
            val scale = LocalDensity.current.fontScale
            val columns = when {
                maxWidth >= 264.dp * scale -> 3
                maxWidth >= 172.dp * scale -> 2
                else -> 1
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                playerBackgroundNames.entries.chunked(columns).forEach { group ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((key, label) in group) {
                            val selected = draft.mode == key
                            Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
                                .background(if (selected) theme.primary else theme.onSurface.copy(.055f))
                                .selectable(selected, enabled, Role.RadioButton) { update(draft.copy(mode = key)) }
                                .padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                                Text(label, style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) theme.onPrimary else theme.onSurface)
                            }
                        }
                    }
                }
            }
        }
        if (custom != null) PictureSource(state, choose)
        val hint = when {
            custom != null && state.picture.damaged -> "请重新选图或移除记录。保留原记录时暂用柔和光晕。"
            custom?.unavailable == true && independent -> "独立图片已不可用。请重新选择或改用主背景，当前显示柔和光晕。"
            custom?.unavailable == true -> "主背景图片已不可用。请在外观设置中重新选择，当前显示柔和光晕。"
            custom != null && custom.image == null && independent -> "正在读取独立图片，暂用柔和光晕。"
            custom != null && custom.image == null -> "暂无主背景图片。可在外观设置中选图，也可为播放页单独选图。"
            demo -> "此处使用示意封面。播放时若无可用封面，将显示柔和光晕。"
            custom != null && state.preview != null -> "新图片仅供预览，保存后生效。图片和来源选择不随偏好备份。"
            custom != null -> "图片和来源选择仅保存在本机，不随偏好备份。"
            draft.mode == "main" -> "跟随应用主界面的背景和配色，不改变已选的播放页独立图片。"
            draft.mode == "acrylic" -> "增强封面色彩，叠加斜向光泽和细纹。"
            draft.mode == "frosted" -> "柔化封面轮廓，保留大块色彩。"
            draft.mode == "cover" -> "用完整清晰的封面铺满背景，边缘会随窗口裁切。"
            draft.mode == "quicksand" -> "两层封面缓慢交叠，暂停时停在当前画面。"
            else -> "从封面提取颜色，搭配主题色形成光晕。"
        }
        Text(hint, style = MaterialTheme.typography.bodySmall, color = theme.onSurfaceVariant)
        if (draft.flow && !draft.coverBase && art.cover == null) {
            Text("暂无歌曲封面，暂不叠加流沙。", style = MaterialTheme.typography.bodySmall,
                color = theme.onSurfaceVariant)
        }
        Text("背景强度  ${draft.strength}%", style = MaterialTheme.typography.labelLarge)
        Slider(
            value = draft.strength.toFloat(), enabled = enabled, valueRange = 0f..100f,
            modifier = Modifier.semantics { contentDescription = "背景强度" },
            onValueChange = { update(draft.copy(strength = it.roundToInt())) }
        )
        if (draft.mode != "quicksand") {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(draft.flow, enabled, Role.Switch) {
                    update(draft.copy(flow = it, motion = it || draft.motion))
                }, verticalAlignment = Alignment.CenterVertically) {
                Text("叠加流沙", Modifier.weight(1f))
                Switch(checked = draft.flow, onCheckedChange = null, enabled = enabled)
            }
        }
        if (draft.moves) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(draft.motion, enabled, Role.Switch) { update(draft.copy(motion = it)) },
                verticalAlignment = Alignment.CenterVertically) {
                Text("播放时流动", Modifier.weight(1f))
                Switch(checked = draft.motion, onCheckedChange = null, enabled = enabled)
            }
            if (reduced) Text("当前采用静态背景。省电、低内存、读屏或关闭动画时会暂停流动。",
                style = MaterialTheme.typography.bodySmall, color = theme.onSurfaceVariant)
        }
    }
}

/** Changing source keeps a previously chosen document. Only explicit removal clears it on save. */
@Composable
private fun PictureSource(state: ControlDraft, choose: () -> Unit) {
    val selected = state.picture
    val hasPicture = selected.document != null
    val enabled = state.enabled
    if (selected.damaged) {
        Text("独立图片记录损坏", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
    } else if (hasPicture) {
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            for (use in listOf(false, true)) {
                val active = selected.independent == use
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(active, enabled, Role.RadioButton) { state.chooseIndependent(use) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (use) "播放页独立图" else "跟随主背景", Modifier.weight(1f))
                    RadioButton(selected = active, onClick = null, enabled = enabled)
                }
            }
        }
    } else Text("跟随主背景", style = MaterialTheme.typography.labelLarge)
    OutlinedButton(onClick = choose, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(when {
            state.reading -> "正在读取图片…"
            selected.damaged -> "重新选择独立图片"
            hasPicture -> "更换独立图片"
            else -> "选择独立图片"
        })
    }
    if (hasPicture || selected.damaged) {
        TextButton(onClick = state::remove, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text("移除独立图片")
        }
    } else if (state.original.document != null || state.original.damaged) {
        Text("保存后移除独立图片并跟随主背景。原文件不变。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
