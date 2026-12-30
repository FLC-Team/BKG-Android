package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/** Wake when the displayed minute changes, and re-sample on return from the background. */
@Composable
private fun registrationDelay(status: RegistrationStatus): Long {
    val owner = LocalLifecycleOwner.current
    var remaining by remember(status) { mutableLongStateOf(Catalog.registration.waitMillis()) }
    LaunchedEffect(owner, status) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                remaining = Catalog.registration.waitMillis()
                if (remaining <= 0) break
                delay((remaining - 1) % 60_000L + 1)
            }
        }
    }
    return remaining
}

/** Opening the explanation, dismissing it and recreating the activity do not submit anything.
 * Only a fresh confirmation can send another request after an uncertain service response.
 */
@Composable
internal fun RegistrationRow(
    status: RegistrationStatus, guest: Boolean, scanning: Boolean,
    submit: (RegistrationStatus) -> Unit
) {
    var confirming by remember(status, guest, scanning) { mutableStateOf(false) }
    val action = status.action
    val remaining = if (guest && action == RegistrationAction.REQUEST) registrationDelay(status) else 0L
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
            Text("设备注册", style = MaterialTheme.typography.titleSmall)
            val message = when {
                !guest && action != null -> "退出账号后可处理本机注册信息。"
                else -> status.message
            }
            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (remaining != 0L) Text(
                if (remaining < 0) "本次运行已尝试 3 次，请稍后重启应用再试。"
                else "约 ${(remaining + 59_999) / 60_000} 分钟后可重新申请。",
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (status.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        if (guest && action != null && remaining == 0L) {
            TextButton(enabled = !scanning, onClick = {
                if (action == RegistrationAction.REQUEST) confirming = true else submit(status)
            }) {
                Text(when (action) {
                    RegistrationAction.REQUEST -> "了解并注册"
                    RegistrationAction.READ -> "重新读取"
                    RegistrationAction.SAVE -> "重试保存"
                })
            }
        }
    }
    if (confirming) PaneAlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("向酷狗注册这台设备？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("应用会用本次安装的随机标识生成设备编号并发送给酷狗。不会读取硬件序列号、手机号或传感器信息。")
                Text("返回的标识由本机加密保存，用于后续在线请求。升级应用或退出账号后仍会保留。")
                if (status == RegistrationStatus.UNKNOWN) Text(status.message, color = MaterialTheme.colorScheme.error)
                Text("此功能仍在测试。跳过注册也可以扫码登录或播放本地音乐。")
            }
        },
        confirmButton = { TextButton({
            confirming = false
            submit(status)
        }) { Text("确认注册") } },
        dismissButton = { TextButton({ confirming = false }) { Text("暂不注册") } }
    )
}
