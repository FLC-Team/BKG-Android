package cn.flc.bk

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cn.flc.bk.player.Track
import java.io.FileNotFoundException
import kotlinx.coroutines.*

/** Limit file checks to settled, visible local rows. A successful same-URI regrant can
 * leave Room data unchanged, so also recheck after an import or return from Settings.
 */
@Composable
internal fun missingLocalAudio(raw: String, failedPlay: Boolean): Boolean {
    val context = LocalContext.current.applicationContext
    val revision by localCoverRevision.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var missing by remember(raw, revision) { mutableStateOf(false) }
    LaunchedEffect(raw, lifecycle, revision, failedPlay) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!failedPlay) delay(180L)
            missing = withContext(localFileProbes) { localFileIssue(raw, context::localFileLength) != null }
        }
    }
    return missing
}

private fun Exception.localMessage(): String = when (this) {
    is CancellationException -> throw this
    is LocalSelectionError -> reason
    is FileNotFoundException -> "文件已移走或存储设备不可用，请重新选择"
    is SecurityException -> "未取得长期读取权限，请从系统文件选择器重新选择"
    is IllegalArgumentException -> "文件不是可读的音频，请重新选择"
    else -> {
        android.util.Log.w("Library", "relink: " + javaClass.simpleName)
        "无法读取或保存此音频，请检查文件和存储空间"
    }
}

/** Register once on the local shelf, not inside a recycled row. Returning from the
 * document picker after rotation still resolves the original ID and URI in Room.
 */
@Composable
internal fun rememberAudioRecovery(model: BrowseModel): (Track) -> Unit {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var id by rememberSaveable(model.owner) { mutableStateOf<String?>(null) }
    var previous by rememberSaveable(model.owner) { mutableStateOf<String?>(null) }
    var picked by rememberSaveable(model.owner) { mutableStateOf<Uri?>(null) }
    var review by remember(model, picked) { mutableStateOf<LocalReview?>(null) }
    var saving by remember(model, picked) { mutableStateOf(false) }
    var error by remember(model, picked) { mutableStateOf<String?>(null) }
    fun reset() { id = null; previous = null; picked = null }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri == null || id == null || previous == null) reset() else picked = uri
    }
    fun launch() {
        picked = null
        try {
            picker.launch(arrayOf("audio/*"))
        } catch (_: ActivityNotFoundException) {
            reset()
            model.notify("未找到系统文件选择器")
        } catch (_: SecurityException) {
            reset()
            model.notify("系统未允许选择文件")
        }
    }
    LaunchedEffect(model, id, previous, picked) {
        val row = id ?: return@LaunchedEffect
        val old = previous ?: return@LaunchedEffect
        val uri = picked ?: return@LaunchedEffect
        try {
            review = context.reviewAudio(Catalog.db, row, old, uri)
        } catch (e: Exception) {
            error = e.localMessage()
        }
    }
    if (picked != null) {
        val result = review
        val message = error
        PaneAlertDialog(
            onDismissRequest = { if (!saving) reset() },
            title = { Text(if (message != null) "未更改原记录" else "重新关联本地音乐") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when {
                        message != null -> Text(message)
                        result == null -> Text("正在核对所选文件…")
                        else -> {
                            AudioSummary("原记录", result.original)
                            AudioSummary("所选音频", result.candidate)
                            if (result.inspected.version == null) {
                                Text("此来源无法核实文件版本，请仔细比对歌曲信息。确认时将重新读取。",
                                    color = MaterialTheme.colorScheme.primary)
                            }
                            Text("请确认是同一首录音。仅更新读取位置，保留喜欢和歌词，不会修改或删除文件。")
                        }
                    }
                    if (saving || result == null && message == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            dismissButton = { TextButton(::reset, enabled = !saving) { Text("取消") } },
            confirmButton = {
                if (message != null) TextButton(::launch) { Text("重新选择") }
                else if (result != null) TextButton({
                    if (!saving) {
                        saving = true
                        scope.launch {
                            try {
                                context.restoreAudio(model, result)
                                reset()
                                model.notify("已恢复关联，可重新播放")
                            } catch (e: Exception) {
                                error = e.localMessage()
                            } finally {
                                saving = false
                            }
                        }
                    }
                }, enabled = !saving && !model.scanning) { Text("确认关联") }
            }
        )
    }
    return { track ->
        if (model.scanning) model.notify("扫描结束后可重新选择文件")
        else if (id == null && track.uri != null) {
            id = track.id
            previous = track.uri
            launch()
        }
    }
}

@Composable
private fun AudioSummary(label: String, song: Track) {
    val seconds = song.durationMs / 1000
    val duration = if (song.durationMs > 0) "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}" else "未知时长"
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(song.title, style = MaterialTheme.typography.titleMedium)
        Text(listOf(song.artist, song.album, duration).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall)
    }
}
