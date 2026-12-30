package cn.flc.bk.widget

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.flc.bk.R
import cn.flc.bk.SettingsLink
import cn.flc.bk.player.PlaybackTileService
import kotlinx.coroutines.*

private const val controls = "下拉快捷设置即可播放或暂停，也可取消等待或自动恢复。"
private const val manual = "下拉展开快捷设置，点“编辑”，将 BetterKuGou 添加到面板。"

internal enum class TileAddition {
    Added, AlreadyAdded, Declined, InProgress, Unconfirmed, Manual
}

/** Give each prompt its own reply. SystemUI can answer after navigation, rotation
 * or a timeout. Its callback retains no activity and cannot complete a later request.
 */
@RequiresApi(33)
internal suspend fun requestTileAddition(
    timeoutMs: Long = 65_000L,
    submit: ((Int) -> Unit) -> Unit
): TileAddition {
    val reply = CompletableDeferred<Int>()
    try {
        submit { reply.complete(it) }
        return when (withTimeoutOrNull(timeoutMs) { reply.await() }) {
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> TileAddition.Added
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> TileAddition.AlreadyAdded
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> TileAddition.Declined
            StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS -> TileAddition.InProgress
            null -> TileAddition.Unconfirmed
            else -> TileAddition.Manual
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        // Some launchers do not offer the status bar service or disallow its prompt.
        return TileAddition.Manual
    } finally {
        reply.cancel()
    }
}

/** Only a deliberate tap on the visible row may ask SystemUI to add the tile.
 * The result describes this prompt, never a persisted claim about the user's panel.
 */
@Composable
internal fun TileSettings(title: String) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<TileAddition?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        pending?.cancel()
        pending = null
        result = null
    }
    val detail = when (result) {
        TileAddition.Added -> "添加成功。$controls"
        TileAddition.AlreadyAdded -> "已添加 BetterKuGou。$controls"
        TileAddition.Declined -> "本次未添加。$manual"
        TileAddition.InProgress -> "系统正在处理添加请求，请稍后再试。"
        TileAddition.Unconfirmed -> "未收到系统确认，请先查看面板。$manual"
        else -> if (Build.VERSION.SDK_INT < 33 || result == TileAddition.Manual) "$controls$manual" else controls
    }
    if (Build.VERSION.SDK_INT < 33 || result == TileAddition.Manual ||
        result == TileAddition.Added || result == TileAddition.AlreadyAdded) {
        Column(Modifier.padding(vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    SettingsLink(title, value = if (pending != null) "等待确认" else "添加磁贴", detail = detail, enabled = pending == null) {
        if (pending != null || !scope.isActive || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@SettingsLink
        result = null
        // Install the guard before the request. A missing system service may reply immediately.
        pending = scope.launch(start = CoroutineStart.LAZY) {
            result = requestTileAddition { reply ->
                val manager = context.getSystemService(StatusBarManager::class.java)
                if (manager == null) reply(StatusBarManager.TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE)
                else manager.requestAddTileService(
                    ComponentName(context, PlaybackTileService::class.java), "BetterKuGou",
                    Icon.createWithResource(context, R.drawable.bk_tile), context.mainExecutor
                ) { reply(it) }
            }
            pending = null
        }
        pending?.start()
    }
}
