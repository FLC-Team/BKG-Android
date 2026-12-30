package cn.flc.bk.lyrics

import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.Button
import cn.flc.bk.TextButton
import cn.flc.bk.importLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Keep all source annotations visible for review. Process their text before exposing any
 * row, including to accessibility services. Only the caller's original version can be used.
 */
@Composable
internal fun VersionPreviewPane(
    preview: LyricVersionPreview, track: String, busy: Boolean, problem: String?,
    back: () -> Unit, use: () -> Unit, position: LazyListState = rememberLazyListState(), reading: Boolean = false
) {
    val app = LocalContext.current.applicationContext
    val revision by LyricSettingsRevision.collectAsStateWithLifecycle()
    var retry by remember(preview) { mutableIntStateOf(0) }
    var visible by remember(preview, revision, retry) { mutableStateOf<LyricVersionPreview?>(null) }
    var failed by remember(preview, revision, retry) { mutableStateOf(false) }
    LaunchedEffect(preview, revision, retry) {
        try {
            // A failed preference commit may be visible until rollback. Release the
            // shared write lock before parsing display text or indexing long lines.
            val settings = withContext(Dispatchers.IO) {
                importLock.withLock { readLyricSettings(app, preview.offsetKey) }
            }
            val result = preview.render(settings)
            if (LyricSettingsRevision.value == revision) visible = result
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("LyricPreview", "render failed: " + e.javaClass.simpleName)
            failed = true
        }
    }
    val page = visible
    if (page != null) PreviewContent(page, track, busy, problem, back, use, position, reading)
    else Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp)) {
            Text(if (failed) "暂时无法生成歌词预览" else "正在生成歌词预览")
            Row {
                TextButton(back, enabled = !busy || reading) { Text("返回") }
                if (failed) TextButton({ retry++ }, enabled = !busy) { Text("重试") }
            }
        }
    }
}

@Composable
private fun PreviewContent(
    preview: LyricVersionPreview, track: String, busy: Boolean, problem: String?,
    back: () -> Unit, use: () -> Unit, position: LazyListState, reading: Boolean
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(Modifier.sizeIn(maxWidth = 560.dp, maxHeight = 660.dp), shape = MaterialTheme.shapes.extraLarge,
        color = colors.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp)) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = position,
                contentPadding = PaddingValues(vertical = 8.dp)) {
                item {
                    Text(if (preview.draft) "草稿预览" else "版本预览", Modifier.semantics { heading() },
                        style = type.titleLarge)
                    Text(track, Modifier.padding(top = 8.dp), color = colors.primary, style = type.titleSmall)
                    Text(preview.label, style = type.titleMedium)
                    Text(preview.summary, Modifier.padding(vertical = 4.dp), style = type.bodyMedium)
                    Text(when {
                        preview.draft -> "尚未保存 · 新版本从同步 0 ms 开始"
                        preview.inUse -> "使用中 · ${timingLabel(preview.offset)}"
                        else -> "尚未切换 · ${timingLabel(preview.offset)}"
                    }, color = colors.onSurfaceVariant, style = type.bodySmall)
                    Text("按当前文字偏好预览，编辑时保留原文。", color = colors.onSurfaceVariant, style = type.bodySmall)
                    if (preview.languageReset) {
                        Text("时间结构已更改，副本未沿用旧翻译和音译。", Modifier.padding(top = 6.dp),
                            color = colors.tertiary, style = type.bodySmall)
                    }
                }
                items(preview.size) { index ->
                    val piece = remember(preview, index) { preview.piece(index) }
                    piece.heading?.let { heading ->
                        HorizontalDivider(Modifier.padding(top = 14.dp, bottom = 8.dp))
                        Text(heading, color = colors.primary, style = type.labelMedium)
                    }
                    if (piece.label.isEmpty()) Text(piece.text, style = type.bodyLarge)
                    else Text("${piece.label} · ${piece.text}", color = colors.onSurfaceVariant, style = type.bodyMedium)
                }
            }
            HorizontalDivider()
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (problem != null) Text(problem, style = type.bodySmall, color = colors.error)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(back, enabled = !busy || reading, modifier = Modifier.weight(1f, fill = false)) {
                    Text(when {
                        reading -> "取消核对"
                        preview.draft -> "返回编辑"
                        else -> "返回列表"
                    })
                }
                if (!preview.draft && !preview.inUse) {
                    Button(use, enabled = !busy, modifier = Modifier.weight(1f, fill = false),
                        contentPadding = PaddingValues(horizontal = 10.dp)) { Text("使用此版本") }
                }
            }
        }
    }
}
