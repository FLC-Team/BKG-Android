package cn.flc.bk

import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.Playback
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

private data class UsageResult(
    val usage: ArtworkUsage? = null, val policy: ArtworkStoragePolicy? = null, val failed: Boolean = false
)

/** The browser owns this draft. Rotation and recycling a settings row never repeat a commit. */
internal class ArtworkPolicyEditor(
    private val scope: CoroutineScope, private val notify: (String) -> Unit,
    private val write: suspend (ArtworkStoragePolicy, ArtworkStoragePolicy) -> Boolean
) {
    var original by mutableStateOf<ArtworkStoragePolicy?>(null)
        private set
    var draft by mutableStateOf(ArtworkStoragePolicy())
        private set
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    fun open(value: ArtworkStoragePolicy) {
        if (original != null || busy) return
        original = value
        draft = if (value.damaged) ArtworkStoragePolicy(enabled = false) else value
        failed = false
    }

    // Two actions can arrive before Compose has produced an updated row. Merge each into
    // the live draft, not the snapshot captured by the previous frame.
    fun toggle() = change(draft.copy(enabled = !draft.enabled))
    fun limit(value: Int) = change(draft.copy(limitMiB = value))

    private fun change(value: ArtworkStoragePolicy) {
        if (original == null || busy) return
        draft = value
        failed = false
    }

    fun dismiss() { if (!busy) original = null }

    /** Compare against the opening value, never an updated usage report from another window. */
    fun save() {
        val expected = original ?: return
        val next = draft
        if (busy || expected == next) return
        busy = true
        failed = false
        scope.launch {
            try {
                val saved = write(expected, next)
                ensureActive()
                if (saved) {
                    original = null
                    notify("离线封面设置已保存")
                } else failed = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Artwork", "policy: " + e.javaClass.simpleName)
                failed = true
            } finally {
                busy = false
            }
        }
    }
}

/** Capacity changes can discard cached copies. Apply only after an explicit confirmation. */
@Composable
internal fun ArtworkPolicyDialog(editor: ArtworkPolicyEditor, signedIn: Boolean) {
    val original = editor.original ?: return
    val next = editor.draft
    val enabled = !editor.busy
    val scroll = rememberScrollState()
    LaunchedEffect(editor.failed) { if (editor.failed) scroll.scrollTo(0) }
    PaneAlertDialog(
        onDismissRequest = editor::dismiss,
        title = { Text("离线封面设置") },
        text = {
            Column(Modifier.verticalScroll(scroll)) {
                if (editor.failed) Text("未能保存。请重试。若其他窗口已更改设置，请取消后重新打开。",
                    color = MaterialTheme.colorScheme.error)
                if (original.damaged) Text("原设置已损坏，已暂停新增保存。确认后将使用下方设置。",
                    color = MaterialTheme.colorScheme.error)
                val foreground = MaterialTheme.colorScheme.onSurface
                Text(if (signedIn) "只对当前账号生效" else "只对访客生效", color = foreground)
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .toggleable(next.enabled, enabled, Role.Switch) { editor.toggle() },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("保存新封面", Modifier.weight(1f), color = foreground)
                    Switch(checked = next.enabled, enabled = enabled, onCheckedChange = null)
                }
                Text("关闭后仍可在线查看封面，并保留已有缓存。仅保存允许缓存的公开封面。",
                    style = MaterialTheme.typography.bodySmall, color = foreground)
                Text("缓存上限", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleSmall, color = foreground)
                Column(Modifier.selectableGroup()) {
                    for (limit in ArtworkStoragePolicy.limits) {
                        val active = next.limitMiB == limit
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(active, enabled, Role.RadioButton) { editor.limit(limit) },
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("$limit MiB", Modifier.weight(1f), color = foreground)
                            RadioButton(selected = active, enabled = enabled, onClick = null)
                        }
                    }
                }
                Text("超出上限时先清理较久未用的封面。使用中的封面会保留，停止使用后再检查。歌单和本地文件不受影响。",
                    style = MaterialTheme.typography.bodySmall, color = foreground)
            }
        },
        confirmButton = {
            TextButton(onClick = editor::save, enabled = enabled && original != next) {
                Text(when {
                    editor.busy -> "保存中…"
                    next.limitMiB < original.limitMiB -> "保存并检查容量"
                    else -> "保存"
                })
            }
        },
        dismissButton = { TextButton(onClick = editor::dismiss, enabled = enabled) { Text("取消") } }
    )
}

private fun List<ArtworkEntry>.storageText(): String {
    val bytes = sumOf { it.size }
    val size = when {
        bytes >= 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0)
        bytes > 0 -> "${(bytes + 1023) / 1024} KiB"
        else -> "0 KiB"
    }
    return "${this.size} 张 · $size"
}

/** Cleanup concerns this account's managed online artwork records only. The preview is immutable
 * so images acquired or replaced after the user opens the dialog cannot be silently included.
 */
@Composable
internal fun ArtworkCacheSettings(model: BrowseModel) {
    val context = LocalContext.current.applicationContext
    val session = remember(model) { Catalog.active.value } ?: return
    if (session.owner != model.owner || session.login?.client !== model.session || !session.isCurrentSession()) return
    var retry by remember(session) { mutableIntStateOf(0) }
    val report by remember(session, retry) {
        combine(ArtworkCache.revision, Playback.state.map { it.activeArtwork() }.distinctUntilChanged()) { _, _ -> Unit }
            .conflate()
            .map {
                val policy = try {
                    ArtworkCache.policy(context, session)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w("Artwork", "read policy: " + e.javaClass.simpleName)
                    null
                }
                try {
                    UsageResult(ArtworkCache.usage(context, session), policy)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w("Artwork", "usage: " + e.javaClass.simpleName)
                    UsageResult(policy = policy, failed = true)
                }
            }
    }.collectAsStateWithLifecycle(initialValue = UsageResult())
    val usage = report.usage
    val policy = report.policy
    val scope = rememberCoroutineScope()
    var preview by remember(session) { mutableStateOf<List<ArtworkEntry>?>(null) }
    var busy by remember(session) { mutableStateOf(false) }
    val who = if (model.signedIn) "当前账号" else "访客"
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("离线封面")
            Text(when {
                report.failed -> "暂时无法统计封面"
                usage == null -> "正在统计…"
                else -> "$who · ${usage.all.storageText()}"
            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (usage?.restoring == true) {
                Text("正在恢复播放队列，暂不清理封面。", style = MaterialTheme.typography.bodySmall)
            } else if (usage != null && usage.removable.size < usage.all.size) {
                Text("使用中的 ${usage.all.size - usage.removable.size} 张已保留",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            usage?.lastWriteProblem?.let { problem ->
                Text(if (problem == ArtworkWriteProblem.SPACE) "存储空间不足，上次加载的封面未能离线保存。"
                    else "上次保存封面失败，请检查可用空间和存储状态。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        if (report.failed) TextButton({ retry++ }) { Text("重试") }
        else TextButton({ preview = usage?.removable }, enabled = !busy && model.artworkEditor.original == null &&
            !usage?.removable.isNullOrEmpty()) {
            Text("清理封面")
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val status = when {
            policy == null && (usage != null || report.failed) -> "暂时无法读取保存设置"
            policy == null -> "正在读取保存设置…"
            policy.damaged -> "设置已损坏，已暂停保存新封面"
            usage?.trimFailed == true -> "回收未完成，已暂停保存新封面 · 上限 ${policy.limitMiB} MiB"
            policy.enabled -> "保存新封面 · 上限 ${policy.limitMiB} MiB"
            else -> "已暂停保存新封面 · 上限 ${policy.limitMiB} MiB"
        }
        Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (policy != null) TextButton({
            if (session.isCurrentSession()) model.artworkEditor.open(policy)
        }, enabled = !busy && preview == null) { Text("封面设置") }
        else if (usage != null) TextButton({ retry++ }) { Text("重试") }
    }
    if (usage?.trimFailed == true && policy?.damaged == false) {
        TextButton(enabled = !busy && preview == null && !usage.restoring, onClick = {
            if (busy || !session.isCurrentSession()) return@TextButton
            busy = true
            scope.launch {
                try {
                    ArtworkCache.retryTrim(context, session)
                    retry++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Artwork", "retry trim: " + e.javaClass.simpleName)
                    if (session.isCurrentSession()) model.notify("未能重新检查封面，请稍后重试")
                } finally {
                    busy = false
                }
            }
        }) { Text("重试回收") }
    } else if (usage != null && policy != null && !policy.damaged &&
        usage.all.sumOf { it.size } > policy.limitBytes) {
        Text("当前占用超过上限。使用中的封面会暂时保留。", style = MaterialTheme.typography.bodySmall)
    }
    val selected = preview ?: return
    PaneAlertDialog(
        onDismissRequest = { if (!busy) preview = null },
        scrollBody = true, warning = true,
        title = { Text("清理离线封面？") },
        text = {
            Column {
                Text("$who · ${selected.storageText()}")
                Spacer(Modifier.height(10.dp))
                Text("仅移除未使用的在线封面，下次联网查看时重新加载。保留播放中的封面、歌单快照和本地文件。")
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            }
        },
        confirmButton = {
            TextButton({
                if (!busy && session.isCurrentSession()) {
                    busy = true
                    scope.launch {
                        try {
                            val count = ArtworkCache.clear(context, session, selected)
                            if (session.isCurrentSession()) {
                                model.notify(if (count == selected.size) "已清理 $count 张封面"
                                    else "已清理 $count 张，部分封面正在使用、已变化或无法移除")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w("Artwork", "clear: " + e.javaClass.simpleName)
                            if (session.isCurrentSession()) model.notify("清理未完成，请稍后重试")
                        } finally {
                            preview = null
                            busy = false
                        }
                    }
                }
            }, enabled = !busy) { Text("确认清理") }
        },
        dismissButton = { TextButton({ preview = null }, enabled = !busy) { Text("取消") } }
    )
}
