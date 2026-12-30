package cn.flc.bk

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.Network
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PreloadConditions
import cn.flc.bk.player.PreloadMonitor
import cn.flc.bk.player.PreloadPolicy

internal data class PreloadMessage(val title: String, val detail: String)

/** Describe eligibility, never claim the next grant or buffer has already been acquired. */
internal fun PreloadPolicy.message(conditions: PreloadConditions): PreloadMessage {
    if (!enabled) return PreloadMessage("预加载已关闭", "播放到下一首时再准备音源。")
    if (!allowsLocal(conditions)) {
        return PreloadMessage("预加载已暂停", "电量偏低或系统正在省电，恢复后可继续预加载。")
    }
    if (!allowsNetwork(conditions)) {
        val reason = if (conditions.network == Network.METERED) "当前使用计费网络" else "网络不可用或尚未稳定"
        return PreloadMessage("仅可预加载本地文件", "$reason，不提前取在线音源或查询曲风。")
    }
    val network = if (conditions.network == Network.METERED) "计费网络，预加载会使用流量" else "非计费网络"
    return PreloadMessage("可预加载本地和在线歌曲", "当前使用$network。")
}

/** Observe conditions only while this page is started. Do not start a player or resolve a URL. */
@Composable
internal fun PreloadStatus() {
    val context = LocalContext.current
    val policy by Playback.preloadPolicy.collectAsStateWithLifecycle()
    var conditions by remember(context) { mutableStateOf(PreloadConditions()) }
    if (policy.enabled) {
        LifecycleStartEffect(context) {
            lateinit var monitor: PreloadMonitor
            monitor = PreloadMonitor(context) { conditions = monitor.conditions }
            monitor.start()
            conditions = monitor.conditions
            onStopOrDispose { monitor.close() }
        }
    }
    val message = policy.message(conditions)
    SettingsDivider()
    Text("${message.title} · ${message.detail}", Modifier.padding(top = 10.dp, bottom = 4.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
