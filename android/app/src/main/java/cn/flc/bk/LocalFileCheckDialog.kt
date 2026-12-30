package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.flc.bk.player.Track

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalFileTools(model: BrowseModel, hasFiles: Boolean, check: () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LocalLyricFolder(model)
        if (hasFiles) TextButton(check, enabled = !model.scanning && !model.localAudio.running) {
            Text("检查文件")
        }
    }
}

/** Keep the list and progress in memory only. A new grant can change access without
 * replacing a Room row, so the artwork revision is also part of the check's identity.
 */
@Composable
internal fun LocalFileCheckDialog(
    model: BrowseModel, rows: List<Track>, recover: (Track) -> Unit, dismiss: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val session = remember(model) { Catalog.active.value }
    val revision = localCoverRevision.collectAsState().value
    FileCheckPanel(rows, revision, busy = model.scanning || model.localAudio.running,
        current = { session != null && session.owner == model.owner && session.login?.client === model.session &&
            session.isCurrentSession() && localCoverRevision.value == revision },
        latest = { Catalog.db.localTracks() }, open = context::localFileLength,
        recover = recover, dismiss = dismiss)
}

@Composable
internal fun FileCheckPanel(
    rows: List<Track>, revision: Int, busy: Boolean, current: () -> Boolean,
    latest: suspend () -> List<Track>, open: suspend (String) -> Long?,
    recover: (Track) -> Unit, dismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var pass by remember { mutableStateOf<LocalFileCheck?>(null) }
    val run = pass
    val stale = run != null && (busy || !run.matches(rows, revision))
    val state = if (stale) FileCheckState.CHANGED else run?.state ?: FileCheckState.READY
    val running = state == FileCheckState.RUNNING
    if (stale && run.state != FileCheckState.CHANGED) {
        SideEffect { run.stop(changed = true) }
    }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose { pass?.stop() }
    }
    fun close() {
        pass?.stop()
        dismiss()
    }
    PaneAlertDialog(
        onDismissRequest = ::close,
        title = { Text("检查本地文件") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state) {
                    FileCheckState.READY -> item {
                        Text("检查本地列表中全部 ${rows.size} 个文件能否打开，包括筛选外的曲目。只检查读取权限和文件大小，不播放、修改或移除文件。")
                    }
                    FileCheckState.RUNNING -> item {
                        val progress by checkNotNull(run).done.collectAsState()
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("已检查 $progress / ${rows.size} 个文件")
                            LinearProgressIndicator(progress = { progress.toFloat() / rows.size.coerceAtLeast(1) },
                                modifier = Modifier.fillMaxWidth())
                        }
                    }
                    FileCheckState.STOPPED -> item { Text("检查已停止，未更改本地列表。") }
                    FileCheckState.CHANGED -> item { Text("本地列表或读取权限已变化，请重新检查。") }
                    FileCheckState.FAILED -> item { Text("无法核对本地列表，请稍后重试。") }
                    FileCheckState.COMPLETE -> {
                        val checked = checkNotNull(run)
                        val issues = checked.issues
                        val count = issues.values.sumOf { it.size }
                        item { Text("可打开 ${rows.size - count} 个 · 待核对 $count 个") }
                        for ((reason, indexes) in issues) {
                            item {
                                Column {
                                    Text("${reason.label} · ${indexes.size} 个",
                                        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                                    Text(reason.hint, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            items(indexes) { index ->
                                val song = checked.rows[index]
                                FileIssueRow(song, index) {
                                    if (pass === checked && checked.state == FileCheckState.COMPLETE &&
                                        !busy && checked.matches(rows, revision) && current()) {
                                        close()
                                        recover(song)
                                    } else checked.stop(changed = true)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (running) TextButton({ run?.stop() }) { Text("停止检查") }
            else TextButton({
                if (pass?.state != FileCheckState.RUNNING && !busy && rows.isNotEmpty() && current()) {
                    val next = LocalFileCheck(rows, revision)
                    pass = next
                    next.start(scope, current, latest, open)
                }
            }, enabled = rows.isNotEmpty() && !busy) {
                Text(if (state == FileCheckState.READY) "开始检查" else "重新检查")
            }
        },
        dismissButton = { TextButton(::close) { Text("关闭") } }
    )
}

@Composable
private fun FileIssueRow(song: Track, index: Int, recover: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${index + 1} · ${song.title.publicMediaLabel() ?: "本地音乐"}",
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            song.artist.publicMediaLabel()?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (song.localReference()) TextButton(recover) { Text("重新选择") }
        else Text("请重新导入", style = MaterialTheme.typography.labelSmall)
    }
}
