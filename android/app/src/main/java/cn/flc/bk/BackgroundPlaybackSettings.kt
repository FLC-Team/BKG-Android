package cn.flc.bk

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackEvent
import cn.flc.bk.player.PlaybackExit
import cn.flc.bk.player.PreviousPlaybackExit
import cn.flc.bk.widget.TileSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class BackgroundStatus(
    val restricted: Boolean?, val powerSave: Boolean?, val optimized: Boolean?,
    val previous: PreviousPlaybackExit?
)

/** Query each setting separately. Missing vendor support is not evidence of a restriction. */
private fun backgroundStatus(app: Context): BackgroundStatus {
    fun read(block: () -> Boolean?): Boolean? = try {
        block()
    } catch (error: RuntimeException) {
        Log.w("Playback", "background status: ${error.javaClass.simpleName}")
        null
    }
    return BackgroundStatus(
        restricted = if (Build.VERSION.SDK_INT < 28) null else read {
            app.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
        },
        powerSave = read { app.getSystemService(PowerManager::class.java)?.isPowerSaveMode },
        optimized = read {
            app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName)?.not()
        },
        previous = PlaybackExit.previous(app)
    )
}

/** The standard app details screen leaves battery policy entirely under user control. */
private fun openDetails(context: Context): Boolean {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

@Composable
internal fun BackgroundPlaybackSettings() {
    var visible by rememberSaveable { mutableStateOf(false) }
    val title = SettingsArea.BackgroundPlayback.title
    SettingsLink(title, detail = "查看播放中断、系统限制和蓝牙耳机续播方式") { visible = true }
    if (!visible) return
    val context = LocalContext.current
    val app = context.applicationContext
    var refresh by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<BackgroundStatus?>(null) }
    var manual by remember { mutableStateOf(false) }
    val events by Playback.events.timeline.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    LaunchedEffect(app, refresh) {
        status = withContext(Dispatchers.IO) { backgroundStatus(app) }
    }
    ActionSheet(title, dismiss = { visible = false }) {
        SessionEvents(events)
        MenuSection("系统与电池")
        MenuCard {
            val result = status
            if (result == null) StatusText("正在读取系统设置…") else {
                StatusText(result.summary())
                SettingsDivider()
                StatusRow {
                    SettingsLink("查看应用信息", detail = when {
                        manual -> "请在系统设置的应用列表中找到 BetterKuGou，查看电池设置。"
                        result.restricted == true -> "后台活动受到限制。可在系统电池设置中检查是否允许后台运行。"
                        else -> "锁屏后经常停播时，请检查后台运行权限。"
                    }) { manual = !openDetails(context) }
                }
            }
        }
        status?.previous?.let { previous ->
            MenuSection("上次进程退出")
            MenuCard {
                StatusText("系统记录为“${previous.reason}”。退出前最后上报的播放状态为“${previous.phase}”。")
            }
        }
        MenuSection("蓝牙耳机续播")
        MenuCard {
            StatusText("耳机键控制了其他应用时，可点 BetterKuGou 的播放按钮或快捷磁贴重新请求音频焦点。")
            SettingsDivider()
            StatusRow { TileSettings("快捷设置磁贴") }
        }
    }
}

internal fun BackgroundStatus.summary() = listOfNotNull(
    when (restricted) {
        true -> "后台活动受限"
        false -> "系统未报告后台限制"
        null -> null
    },
    when (powerSave) {
        true -> "省电模式开启"
        false -> "省电模式关闭"
        null -> null
    },
    when (optimized) {
        true -> "参与电池优化"
        false -> "已豁免电池优化"
        null -> null
    }
).joinToString(" · ").ifEmpty { "无法读取系统限制" }

@Composable
private fun StatusRow(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) { content() }
}

@Composable
private fun StatusText(value: String) {
    Text(value, Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SessionEvents(events: List<PlaybackEvent>) {
    var expanded by remember { mutableStateOf(false) }
    MenuSection("本次中断与恢复")
    MenuCard {
        if (events.isEmpty()) StatusText("暂无中断或恢复记录")
        for ((index, event) in events.asReversed().take(if (expanded) 8 else 1).withIndex()) {
            if (index > 0) SettingsDivider()
            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                Text(event.reason.description(), style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (index == 0) FontWeight.Medium else FontWeight.Normal)
                val place = if (event.background) "后台" else "前台"
                val power = if (event.lowPower) "  ·  低功耗" else ""
                Text((if (index == 0) "最近一次  ·  " else "") + place + power,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (events.size > 1) TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "收起记录" else "查看全部 ${events.size} 条记录")
        }
    }
}
