package cn.flc.bk

import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal val LocalAudioCandidates = compositionLocalOf<LocalCandidates?> { null }

/** One operation per library model. Changing pages or rotating keeps the same progress,
 * while a new session cannot observe or commit a previous session's pass.
 */
internal class LocalIndexControl(
    private val scope: CoroutineScope, private val index: LocalMusicIndex, private val current: () -> Boolean
) {
    val candidates = index.candidates
    val progress = MutableStateFlow(LocalIndexProgress(0, 0))
    private var job: Job? = null
    var running by mutableStateOf(false)
        private set
    var clearing by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
        private set

    fun start(clear: Boolean) {
        if (running || !current() || !scope.isActive) return
        status = ""
        progress.value = LocalIndexProgress(0, 0)
        clearing = clear
        running = true
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = index.update(clear) { progress.value = it }
                if (current()) status = when {
                    clear -> "已清除匹配，本地文件和列表已保留"
                    result.skipped > 0 -> "已记录 ${result.indexed} 个文件，跳过 ${result.skipped} 个无法核对的文件"
                    else -> "已记录 ${result.indexed} 个文件，播放前会再次核对"
                }
            } catch (cancelled: CancellationException) {
                if (current()) status = "已停止，当前匹配数量以上方显示为准"
                throw cancelled
            } catch (error: LocalSelectionError) {
                if (current()) status = error.reason
            } catch (error: Exception) {
                Log.w("Library", "local index update failed: " + error.javaClass.simpleName)
                if (current()) status = "未能更新本机匹配，请稍后重试"
            } finally {
                running = false
            }
        }
    }

    fun cancel() {
        if (!clearing) job?.cancel()
    }
}

@Composable
internal fun LocalIndexButton(control: LocalIndexControl, count: Int, scanning: Boolean) {
    var open by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val candidates by control.candidates.collectAsStateWithLifecycle()
    val progress by control.progress.collectAsStateWithLifecycle()
    val files = candidates?.files ?: 0
    val summary = when {
        control.running && control.clearing -> "清除中…"
        control.running -> "正在核对 ${progress.done} / ${progress.total}"
        candidates == null -> "正在读取…"
        files == 0 -> "未建立匹配"
        else -> "$files 个文件 · ${candidates?.recordings} 份录音"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton({ open = true }) { Text("本机匹配") }
        Subtitle(summary)
    }
    if (open) PaneAlertDialog(
        onDismissRequest = { open = false; confirmClear = false },
        warning = confirmClear,
        title = { Text(if (confirmClear) "清除本机匹配？" else "优先播放本机文件") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(summary, color = MaterialTheme.colorScheme.primary)
                if (confirmClear) {
                    Text("只清除当前身份的匹配记录。保留音频、播放队列和本地列表，正在播放的歌曲不受影响。")
                } else {
                    if (control.running) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (control.status.isNotEmpty()) Text(control.status)
                    Text("从本地列表的 $count 个文件中查找与曲库完全相同的录音。只在本机核对，不上传文件或指纹。游客和各账号分别管理。")
                    Text("仅核对已授权的系统本地音频，单个文件不超过 512 MiB。文件较多时耗时较长，导入新文件后可重新匹配。")
                    Text("播放前再次核对。无法匹配或手动选音质时，按原有权限尝试在线播放。")
                    if (files > 0 && !control.running) TextButton({ confirmClear = true }) { Text("清除匹配记录") }
                }
            }
        },
        confirmButton = {
            when {
                control.running -> TextButton(control::cancel, enabled = !control.clearing) { Text("停止") }
                confirmClear -> TextButton({ confirmClear = false; control.start(true) }) { Text("确认清除") }
                else -> TextButton({ control.start(false) }, enabled = !scanning && count > 0) {
                    Text(if (files > 0) "重新匹配" else "开始匹配")
                }
            }
        },
        dismissButton = {
            TextButton({ if (confirmClear) confirmClear = false else open = false }) {
                Text(if (confirmClear) "取消" else "关闭")
            }
        }
    )
}
