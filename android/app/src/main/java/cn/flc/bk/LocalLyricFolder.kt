package cn.flc.bk

import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Only a user gesture opens the system tree picker. Single-file lyrics remain available independently. */
@Composable
fun LocalLyricFolder(model: BrowseModel) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val revision by Catalog.lyricRevision.collectAsState()
    val folders = remember(model.owner, revision) { lyricFolders(model.owner).sorted() }
    var manage by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun update(uri: Uri, add: Boolean) {
        if (busy) return
        busy = true
        problem = null
        scope.launch {
            try {
                context.updateLyricFolder(model, uri, add)
                model.notify(if (add) "已启用该目录的同名歌词" else "已移除目录授权记录")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LocalLyrics", "directory update: " + e.javaClass.simpleName)
                problem = when (e) {
                    is IllegalArgumentException -> "请选择本机存储卡或内部存储中的歌曲文件夹"
                    is SecurityException -> "未取得目录读取授权，可在播放页单独选择歌词"
                    else -> "未能保存目录设置，请检查存储空间后重试"
                }
            } finally {
                busy = false
            }
        }
    }

    val picker = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) update(uri, true)
    }
    TextButton({ manage = true; problem = null }) {
        Text("同名歌词" + if (folders.isEmpty()) " · 选择目录" else " · ${folders.size} 个目录")
    }
    if (!manage) return
    PaneAlertDialog(
        onDismissRequest = { if (!busy) manage = false },
        title = { Text("同名歌词") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("选择音频和 LRC 所在的文件夹。系统会授予目录读取权限，应用仅在该目录内匹配同名歌词。")
                Text("设置按账号保留。播放页手选的歌词始终优先。", style = MaterialTheme.typography.bodyMedium)
                folders.forEach { raw ->
                    val uri = Uri.parse(raw)
                    val id = remember(raw) {
                        try { uri.lyricFolderId() } catch (_: IllegalArgumentException) { "失效目录" }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(id, Modifier.weight(1f), maxLines = 3)
                        TextButton({ update(uri, false) }, enabled = !busy) { Text("移除") }
                    }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton({
                try {
                    picker.launch(null)
                } catch (e: RuntimeException) {
                    Log.w("LocalLyrics", "tree picker: " + e.javaClass.simpleName)
                    problem = "无法打开目录选择器，可在播放页单独选择歌词"
                }
            }, enabled = !busy) { Text("选择目录") }
        },
        dismissButton = { TextButton({ manage = false }, enabled = !busy) { Text("完成") } }
    )
}
