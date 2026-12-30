package cn.flc.bk.lyrics

import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.flc.bk.IconButton
import cn.flc.bk.PageIcon
import cn.flc.bk.BrowseModel
import cn.flc.bk.PaneDialog
import kotlinx.coroutines.CancellationException

/** Keep the filter and list position behind the editor. Returning from an edit rechecks
 * the on-disk book so deleting the last version also removes its directory row.
 */
@Composable
internal fun SavedLyricsDialog(model: BrowseModel) {
    val editing = model.lyricLibrary != null
    val position = rememberLazyListState()
    var refresh by remember { mutableIntStateOf(0) }
    var catalog by remember { mutableStateOf<SavedLyrics?>(null) }
    var busy by remember { mutableStateOf(true) }
    var failure by remember { mutableStateOf<String?>(null) }
    val failed = failure != null
    val revision by LyricSettingsRevision.collectAsState()
    LaunchedEffect(model, refresh, editing, revision) {
        if (editing) return@LaunchedEffect
        busy = true
        failure = null
        try {
            catalog = model.savedLyrics()
        } catch (e: CancellationException) {
            throw e
        } catch (e: LyricProblem) {
            catalog = null
            failure = e.message ?: "无法完整读取歌词库，请刷新重试。"
        } catch (e: Exception) {
            Log.w("LyricLibrary", "list failed: ${e.javaClass.simpleName}")
            failure = "无法完整读取歌词库，请刷新重试。"
        } finally {
            busy = false
        }
    }
    if (editing) return
    val query = model.savedLyricsQuery
    val rows = remember(catalog, query) { catalog?.filter(query).orEmpty() }
    fun close() {
        model.savedLyricsOpen = false
        model.savedLyricsQuery = ""
    }
    fun search(value: String) {
        model.savedLyricsQuery = value
        position.requestScrollToItem(0)
    }
    PaneDialog(onDismissRequest = ::close) {
        val keyboard = LocalSoftwareKeyboardController.current
        Surface(Modifier.sizeIn(maxWidth = 560.dp, maxHeight = 640.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("已保存的歌词", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton({ refresh++ }, enabled = !busy) { PageIcon(Icons.Default.Refresh, "刷新歌词库") }
                    IconButton(::close) { PageIcon(Icons.Default.Close, "关闭歌词库") }
                }
                OutlinedTextField(query, ::search, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("搜索歌名、歌手或专辑") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    trailingIcon = {
                        if (query.isNotEmpty()) IconButton({ search("") }) { PageIcon(Icons.Default.Clear, "清空歌词搜索") }
                    })
                Spacer(Modifier.height(12.dp))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyColumn(Modifier.weight(1f, fill = false), state = position,
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    failure?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
                    val unreadable = catalog?.unreadable ?: 0
                    if (unreadable > 0) item {
                        Text("有 $unreadable 首的歌词版本无法读取，已保留原文件。", color = MaterialTheme.colorScheme.error)
                    }
                    if (!busy && !failed && rows.isEmpty()) item {
                        Text(if (query.isBlank()) "还没有可列出的歌词。可从歌曲的“更多操作 → 歌词版本”导入本机文件。"
                            else "没有找到匹配的曲目。")
                    }
                    items(rows, key = { it.key }) { row ->
                        val track = row.song
                        Surface(shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.fillMaxWidth().clickable(enabled = !busy && !failed,
                                role = Role.Button, onClickLabel = "查看歌词版本") {
                                model.openLyrics(LyricTarget.fixed(track))
                            }.padding(14.dp)) {
                                Text(track.title.ifBlank { "未命名曲目" }, style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(listOf(track.artist.ifBlank { "未知歌手" }, track.album)
                                    .filter(String::isNotBlank).joinToString(" · "),
                                    maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                Text("${row.count} 个版本 · " + if (row.automatic) "自动匹配" else "手动选择",
                                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    item {
                        Text("仅列出本账号可识别的手选歌词。旧副本若未列出，可从原曲的“歌词版本”查看。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
