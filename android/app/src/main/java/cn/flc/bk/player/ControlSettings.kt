package cn.flc.bk.player

import android.app.Activity
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.flc.bk.TextButton
import cn.flc.bk.PaneAlertDialog
import cn.flc.bk.PictureImage
import cn.flc.bk.PlayerPicture
import cn.flc.bk.commitPlayerPicture
import cn.flc.bk.importLock
import cn.flc.bk.lyrics.LyricSettingsRevision
import cn.flc.bk.previewPlayerPicture
import cn.flc.bk.readControls
import cn.flc.bk.rememberPlayerPicture
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Read only player preferences. A damaged scene field must not replace the existing control choices. */
@Composable
internal fun rememberControlPreferences(): ControlPreferences? {
    val context = LocalContext.current.applicationContext
    val revision by LyricSettingsRevision.collectAsStateWithLifecycle()
    var preferences by remember(context) { mutableStateOf<ControlPreferences?>(null) }
    LaunchedEffect(context, revision) {
        preferences = withContext(Dispatchers.IO) {
            importLock.withLock { context.getSharedPreferences("lyrics", Context.MODE_PRIVATE).readControls() }
        }
    }
    return preferences
}

/** Stop background playback without removing the user's queue, unlike the separate clear action. */
@Composable
internal fun ExitPlaybackButton(afterExit: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    TextButton(onClick = { confirming = true }, contentPadding = PaddingValues(horizontal = 6.dp)) {
        Text("退出播放", maxLines = 1)
    }
    if (confirming) {
        PaneAlertDialog(
            onDismissRequest = { confirming = false },
            scrollBody = true, warning = true,
            title = { Text("退出播放？") },
            text = {
                Text("停止后台播放，关闭媒体通知和悬浮歌词。保留已确认的队列和进度，下次点播放即可继续。")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    Playback.exitPlayback()
                    afterExit()
                }) { Text("退出播放") }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } }
        )
    }
}

/** Reattach on rotation without serializing the document, bitmap or in-flight operation. */
@Composable
internal fun rememberControlDraft(initial: ControlPreferences, picture: PlayerPicture): ControlDraft {
    val context = LocalContext.current
    val editor = viewModel<ControlEditor>()
    val key = rememberSaveable { UUID.randomUUID().toString() }
    val state = remember(editor, key) { editor.open(key, picture, initial) }
    DisposableEffect(state) {
        onDispose {
            if ((context as? Activity)?.isChangingConfigurations != true) editor.release(state)
        }
    }
    return state
}

@Composable
internal fun ControlSettingsDialog(
    initial: ControlPreferences, sessionActive: Boolean, art: PlayerArtwork, tint: Color,
    playing: Boolean, reduced: Boolean, afterExit: () -> Unit, close: () -> Unit
) {
    val app = LocalContext.current.applicationContext
    val state = rememberControlDraft(initial, rememberPlayerPicture())
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        state.selected(uri) { app.previewPlayerPicture(it) }
    }
    ControlSettingsPanel(state, sessionActive, art, tint, playing, reduced, afterExit, close,
        choose = { state.pick { picker.launch(arrayOf("image/*")) } },
        save = {
            state.save { next, settings, reselected, committing ->
                app.commitPlayerPicture(state.original, next, settings, state.initial, reselected = reselected,
                    onCommitting = committing)
            }
        })
}

@Composable
internal fun ControlSettingsPanel(
    state: ControlDraft, sessionActive: Boolean, art: PlayerArtwork, tint: Color,
    playing: Boolean, reduced: Boolean, afterExit: () -> Unit, close: () -> Unit,
    choose: () -> Unit, save: () -> Unit,
    image: @Composable () -> PictureImage = { rememberCustomPicture(state.picture, state.preview) }
) {
    if (state.saved) {
        LaunchedEffect(state) { close() }
        return
    }
    val controls = state.controls
    val enabled = state.enabled
    val scroll = rememberScrollState()
    LaunchedEffect(state.notice) { if (state.notice != null) scroll.scrollTo(0) }
    fun dismiss() {
        if (state.cancel()) close()
    }
    PaneAlertDialog(
        onDismissRequest = ::dismiss,
        title = {
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(false, true).forEach { background ->
                    val active = state.backgroundTab == background
                    val c = MaterialTheme.colorScheme
                    Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.large)
                        .background(if (active) c.primaryContainer else Color.Transparent)
                        .selectable(active, enabled = enabled, role = Role.Tab) { state.backgroundTab = background },
                        contentAlignment = Alignment.Center) {
                        Text(if (background) "背景" else "播放控件", style = MaterialTheme.typography.titleMedium,
                            color = if (active) c.onPrimaryContainer else c.onSurfaceVariant)
                    }
                }
            }
        },
        text = {
            if (state.backgroundTab) {
                val custom = if (controls.background.mode == "custom") image() else null
                BackgroundOptions(state, art, tint, playing, reduced, custom, choose)
            } else Column(Modifier.verticalScroll(scroll)) {
                state.notice?.let {
                    Text(it, Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(controls.show, enabled, Role.Switch) { state.change(controls.copy(show = it)) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("显示播放控件", Modifier.weight(1f))
                    Switch(checked = controls.show, onCheckedChange = null, enabled = enabled)
                }
                if (!controls.show) Text("已隐藏进度条和播放键。可从右上角播放设置重新开启，读屏和音频中断时仍会显示。",
                    style = MaterialTheme.typography.bodySmall)
                Text("控件密度", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Column(Modifier.selectableGroup()) {
                    listOf(false, true).forEach { simple ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(controls.compact == simple, enabled, Role.RadioButton) {
                                state.change(controls.copy(compact = simple))
                            },
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(if (simple) "精简" else "完整", Modifier.weight(1f))
                            RadioButton(selected = controls.compact == simple, onClick = null, enabled = enabled)
                        }
                    }
                }
                Text("精简模式保留进度、前后曲和播放键，播放模式和队列移至顶部。",
                    style = MaterialTheme.typography.bodySmall)
                HorizontalDivider(Modifier.padding(top = 16.dp, bottom = 8.dp))
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(controls.autoHide, enabled && controls.show, Role.Switch) { state.change(controls.copy(autoHide = it)) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("自动隐藏", Modifier.weight(1f))
                    Switch(checked = controls.autoHide, onCheckedChange = null, enabled = enabled && controls.show)
                }
                Text("播放或暂停时静置约 3 秒收起底部控件，轻触或按键可唤回。浏览歌词和读屏时保持显示。",
                    style = MaterialTheme.typography.bodySmall)
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text("键盘操作", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Text("焦点在播放器时，Ctrl + ← / → 切歌，F 展开或收起，L 切换歌词或换边。" +
                    "进度条上用 ← / → 调整 5 秒，空格播放或暂停。队列中用 Ctrl + F 搜索，Esc 逐层返回。",
                    style = MaterialTheme.typography.bodySmall)
                if (sessionActive && enabled) {
                    HorizontalDivider(Modifier.padding(top = 12.dp))
                    ExitPlaybackButton(afterExit)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = enabled, onClick = save) {
                Text(when {
                    state.committing -> "保存中…"
                    state.saving -> "检查中…"
                    else -> "保存"
                })
            }
        },
        dismissButton = { TextButton(onClick = ::dismiss, enabled = !state.committing) { Text("取消") } }
    )
}
