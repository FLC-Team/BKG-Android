package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Opaque, in-memory identity of one login's uninterrupted opt-in period. */
internal class HistoryConsent

/** A ticket exists only for a new threshold crossing. It cannot be restored or retried. */
internal class HistoryTicket(val audioId: String, val seconds: Long, val epoch: HistoryConsent) {
    var consumed = false
}

/** Limit uploads to one login and the uninterrupted period for which the user gave consent. */
internal class HistorySync(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val readSetting: suspend () -> Boolean,
    private val storeSetting: suspend (Boolean) -> Boolean,
    private val send: suspend (String, Long) -> Unit
) {
    private var epoch = HistoryConsent()
    private var uploads = SupervisorJob(scope.coroutineContext[Job])
    var enabled by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var disablePending by mutableStateOf(false)
        private set
    var feedback by mutableStateOf<String?>(null)
        private set

    companion object { private val settings = Mutex() }

    fun restore() {
        saving = true
        scope.launch {
            try {
                val result = settings.withLock { readSetting() }
                if (current()) enabled = result
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                feedback = "未能读取同步偏好，本次暂不上传"
            } finally { saving = false }
        }
    }

    /** A failed opt-out is still effective in memory. Allow retrying the same
     * value without ever opening a new period of consent. */
    fun choose(value: Boolean) {
        if (saving || !current() || value == enabled && !(disablePending && !value)) return
        epoch = HistoryConsent()
        uploads.cancel()
        uploads = SupervisorJob(scope.coroutineContext[Job])
        if (!value) {
            enabled = false
        }
        saving = true
        feedback = null
        fun failed() {
            if (!value) disablePending = true
            feedback = if (disablePending) "本次已停用同步，但关闭状态未保存。重启后可能恢复，请重试。"
                else "同步偏好未保存，本次已停用，请重试"
        }
        scope.launch {
            try {
                val ok = withContext(NonCancellable) { settings.withLock { storeSetting(value) } }
                if (!current()) return@launch
                if (ok) {
                    enabled = value
                    disablePending = false
                } else failed()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed()
            } finally { saving = false }
        }
    }

    /** Check both ends of each playback interval. Off → on between two samples changes identity. */
    fun consent(song: Track): HistoryConsent? = epoch.takeIf {
        enabled && !saving && current() && song.uri == null && song.id.startsWith("kg:") && safeId(song.audioId)
    }

    fun ticket(song: Track, seconds: Long, claim: HistoryConsent? = consent(song)): HistoryTicket? {
        if (claim == null || claim !== consent(song) || seconds !in 1..99_999_999_999L) return null
        return HistoryTicket(song.audioId, seconds, claim)
    }

    /** Dispatch only after the player has committed its reported flag. Never retry an unknown result. */
    fun committed(ticket: HistoryTicket) {
        if (ticket.consumed) return
        ticket.consumed = true
        fun valid() = enabled && !saving && current() && epoch === ticket.epoch
        if (!valid()) return
        scope.launch(uploads) {
            try {
                PlaylistSync.withSnapshotLock {
                    if (valid()) send(ticket.audioId, ticket.seconds)
                }
                if (valid()) feedback = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (valid()) feedback = "上次同步未确认，已保留本机记录，不会自动重发"
            }
        }
    }

    fun close() { epoch = HistoryConsent(); enabled = false; scope.cancel() }
}

private const val HISTORY_SETTING = "syncPlayHistory"

/** Desktop defaults to on. Until an explicit app-wide choice, respect any legacy
 * opt-out on this device. A malformed stored setting must never enable uploads. */
internal fun historyEnabled(values: Map<String, *>): Boolean {
    if (HISTORY_SETTING in values) return values[HISTORY_SETTING] == true
    return values.none { (key, value) -> key.endsWith(":uploadPlays") && value != true }
}

internal fun historyFor(active: ActiveScope): HistorySync {
    return HistorySync(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        active::isCurrentSession,
        { withContext(Dispatchers.IO) { historyEnabled(Catalog.prefs.all) } },
        { value -> withContext(Dispatchers.IO) {
            val ok = Catalog.prefs.edit().putBoolean(HISTORY_SETTING, value).commit()
            if (!ok) Catalog.prefs.edit().putBoolean(HISTORY_SETTING, false).apply()
            ok
        } },
        { id, seconds -> Catalog.request(checkNotNull(active.login).client) { uploadPlayHistory(id, seconds) } }
    )
}

@Composable
internal fun HistoryPreference(model: BrowseModel) {
    val sync = model.historyPreference
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 14.dp)) {
            Text(SettingsArea.History.title)
            Text("本机所有账号共用此开关。仅登录后同步当前账号新听的在线歌曲。听满 30 秒或短曲一半时发送曲库编号和时间，不补传旧记录。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            sync.feedback?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (sync.disablePending) TextButton({ sync.choose(false) }, enabled = !sync.saving) {
                Text("重试保存关闭状态")
            }
        }
        Switch(checked = sync.enabled, onCheckedChange = sync::choose, enabled = !sync.saving)
    }
}
