package cn.flc.bk

import android.app.Application
import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.Playback
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

private data class SnapshotOverview(
    val rows: List<SnapshotSummary> = emptyList(),
    val failed: Boolean = false
)

/** Observe only the recording IDs that can change protection, ignoring player progress updates. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun observeSnapshots(owner: String): Flow<SnapshotOverview> =
    Playback.state.map { it.protectedRecordings() }.distinctUntilChanged()
        .flatMapLatest { Catalog.db.watchSnapshots(owner, it) }
        .map { rows -> SnapshotOverview(rows.filter { it.kindFor(owner) != null }) }
        .catch { error ->
            if (error is CancellationException) throw error
            Log.w("Storage", "snapshot overview: ${error.javaClass.simpleName}")
            emit(SnapshotOverview(failed = true))
        }

private fun BrowseModel.owns(scope: ActiveScope) =
    Catalog.active.value === scope && owner == scope.owner && session === scope.login?.client &&
        Account.client === session

private fun BrowseModel.protects(row: SnapshotSummary): Boolean {
    val favorite = accountMusic?.favorite
    return row.protectedByPlayer || sheet?.key == row.shelf ||
        (favorite != null && row.shelf == "$owner:sheet:USER:${favorite.listId}")
}

private fun BrowseModel.storageBlock(): String? = when {
    accountMusic?.pending != null -> "有歌单操作待核对，请先到账号歌单核对结果。"
    accountMusic?.busy == true || prompt != null || (sheet != null && detail.loading) ->
        "正在刷新或编辑歌单，完成后可清理。"
    else -> null
}

/** Use the same lock as all playlist writes, including other windows. Only inspect the journal.
 * Recheck scope and player state at both ends of the Room transaction.
 */
private suspend fun BrowseModel.clearConfirmed(scope: ActiveScope, rows: List<SnapshotSummary>) {
    PlaylistSync.withSnapshotLock {
        val recordings = Playback.state.value.protectedRecordings()
        fun safe() = owns(scope) && !isRefreshingSheet && storageBlock() == null &&
            rows.none { protects(it) } && Playback.state.value.protectedRecordings() == recordings
        if (!safe()) throw SnapshotChanged()
        if (signedIn && AccountPlaylists(getApplication<Application>(), scope).journal() != null) {
            throw SnapshotChanged()
        }
        Catalog.db.removeSnapshots(owner, rows, recordings, ::safe)
    }
}

private fun List<SnapshotSummary>.summary() = "${size} 个快照 · ${sumOf { it.entries.toLong() }} 条曲目"

private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

@Composable
private fun SnapshotRow(row: SnapshotSummary, owner: String, inUse: Boolean, enabled: Boolean, remove: () -> Unit) {
    val kind = row.kindFor(owner) ?: return
    val saved = remember(row.added) {
        Instant.ofEpochMilli(row.added).atZone(ZoneId.systemDefault()).format(timestamp)
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(row.title.ifBlank { kind.label }, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${kind.label} · ${row.entries} 条\n$saved", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (inUse) {
            Text(if (row.protectedByPlayer) "播放保护" else "使用中",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        } else TextButton(remove, enabled = enabled) { Text("移除") }
    }
}

/** This panel lists ordinary metadata snapshots only. No audio files or playlist mutations are involved. */
@Composable
internal fun StorageSettings(model: BrowseModel) {
    val active = remember(model) { Catalog.active.value } ?: return
    if (!model.owns(active)) return
    val scope = rememberCoroutineScope()
    var retry by remember(model) { mutableIntStateOf(0) }
    val overview by remember(model, retry) { observeSnapshots(model.owner) }
        .collectAsStateWithLifecycle(initialValue = null)
    val status = overview
    var open by remember(model) { mutableStateOf(false) }
    var selection by remember(model) { mutableStateOf<List<SnapshotSummary>?>(null) }
    var busy by remember(model) { mutableStateOf(false) }
    var problem by remember(model) { mutableStateOf<String?>(null) }
    val who = if (model.signedIn) "当前账号" else "访客"
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("离线歌单快照")
            Text(when {
                status == null -> "正在统计…"
                status.failed -> "暂时无法读取快照"
                else -> "$who · ${status.rows.summary()}"
            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (status?.failed == true) TextButton({ retry++ }) { Text("重试") }
        else TextButton({ open = true }, enabled = status?.rows?.isNotEmpty() == true) { Text("管理") }
    }
    if (!open || status == null) return
    val rows = status.rows
    val chosen = selection
    val removable = rows.filterNot { model.protects(it) }
    val reason = when {
        status.failed -> "暂时无法读取快照，请关闭后重试。"
        chosen != null && !canRemoveSnapshots(model.owner, chosen, removable) -> "列表或播放状态已变化，请返回重新选择。"
        else -> model.storageBlock()
    }
    fun close() {
        if (busy) return
        if (selection != null) selection = null else open = false
        problem = null
    }
    fun confirm(targets: List<SnapshotSummary>) {
        if (busy || !model.owns(active)) return
        busy = true
        problem = null
        scope.launch {
            try {
                model.clearConfirmed(active, targets)
                open = false
                selection = null
                if (model.owns(active)) model.notify("已移除 ${targets.size} 个离线快照")
            } catch (e: CancellationException) {
                throw e
            } catch (_: SnapshotChanged) {
                selection = null
                problem = "快照正在使用或有操作待核对，未清理。请重新检查列表。"
            } catch (e: Exception) {
                Log.w("Storage", "snapshot removal: ${e.javaClass.simpleName}")
                problem = "未能清理快照，请稍后重试。"
            } finally {
                busy = false
            }
        }
    }
    PaneAlertDialog(
        onDismissRequest = ::close,
        title = { Text(if (chosen == null) "离线歌单快照" else "确认移除快照？") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                val shown = chosen ?: rows
                Text("$who · ${shown.summary()}", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(if (chosen == null)
                    "仅统计普通歌单的曲目信息。已打开的列表和播放相关的快照会保留。"
                else "仅删除所列快照的本机元数据。移除后将无法离线浏览，往日推荐可能无法恢复。")
                Spacer(Modifier.height(6.dp))
                Text("保留我喜欢、云端歌单、播放队列和本地文件。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 10.dp))
                (reason ?: problem)?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.height(10.dp))
                for (row in shown) {
                    HorizontalDivider()
                    if (chosen != null) {
                        Text(row.title.ifBlank { row.kindFor(model.owner)?.label.orEmpty() },
                            Modifier.padding(vertical = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    } else SnapshotRow(row, model.owner, model.protects(row), reason == null) {
                        problem = null
                        selection = listOf(row)
                    }
                }
            }
        },
        dismissButton = { TextButton(::close, enabled = !busy) { Text(if (chosen == null) "关闭" else "返回") } },
        confirmButton = {
            if (chosen == null) {
                if (removable.isNotEmpty()) TextButton({
                    problem = null
                    selection = removable
                }, enabled = reason == null) { Text("清理 ${removable.size} 个快照") }
            } else TextButton({ confirm(chosen) }, enabled = !busy && reason == null) {
                Text("确认移除", color = if (busy || reason != null) LocalContentColor.current else MaterialTheme.colorScheme.error)
            }
        }
    )
}
