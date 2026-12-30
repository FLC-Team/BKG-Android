package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

/** Both sign-in methods are explicit. Merely opening the switch-account menu makes no request. */
@Composable
internal fun LoginButtons(signedIn: Boolean, enabled: Boolean, scan: () -> Unit, mobile: () -> Unit) {
    if (!signedIn) {
        TextButton(onClick = mobile, enabled = enabled) { Text("短信登录") }
        TextButton(onClick = scan, enabled = enabled) { Text("授权 / 扫码") }
        return
    }
    var choosing by remember(enabled) { mutableStateOf(false) }
    Box {
        TextButton(onClick = { choosing = true }, enabled = enabled) { Text("切换账号") }
        if (choosing) ActionSheet("切换账号", { choosing = false }) {
            MenuGrid(listOf(
                MenuAction("短信登录", MenuIcons.message) { choosing = false; mobile() },
                MenuAction("授权 / 扫码", MenuIcons.scan) { choosing = false; scan() }
            ))
        }
    }
}

/** The form lives in memory only. Never put input in a rememberSaveable or an activity Intent.
 * The screen may pause while the user reads a message. Refresh the clock on resume, without
 * scheduling a send when the countdown ends.
 */
@Composable
internal fun MobileLoginDialog(login: MobileLogin) {
    val prompt by login.state.collectAsStateWithLifecycle()
    val form = prompt ?: return
    var visible by remember(login) { mutableStateOf(false) }
    LifecycleResumeEffect(login) {
        visible = true
        login.visible(true)
        onPauseOrDispose {
            visible = false
            login.visible(false)
        }
    }
    // A fast reply can skip rendering SENDING altogether. Observe the new deadline
    // whenever the prompt changes, even if both visible frames are in EDIT.
    val start = login.cooldownStart
    var seconds by remember(login, visible, start) { mutableIntStateOf(login.remainingSeconds()) }
    LaunchedEffect(login, visible, start) {
        if (!visible) return@LaunchedEffect
        do {
            seconds = login.remainingSeconds()
            if (seconds > 0) delay(1000)
        } while (seconds > 0)
    }
    PaneAlertDialog(
        onDismissRequest = login::dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("短信登录") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("试用功能。仅使用本人的酷狗账号。点击发送后，手机号将提交给酷狗。应用不会读取短信。",
                    style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(form.phone, login::editPhone, Modifier.fillMaxWidth(),
                    enabled = form.editable, singleLine = true,
                    label = { Text("中国大陆手机号") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Next),
                    isError = form.phone.length == 11 && !form.validPhone)
                OutlinedTextField(form.code, login::editCode, Modifier.fillMaxWidth(),
                    enabled = form.editable, singleLine = true,
                    label = { Text("短信验证码") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done))
                OutlinedButton(onClick = login::sendCode,
                    enabled = visible && form.editable && form.validPhone && seconds == 0) {
                    Text(if (seconds > 0) "${seconds} 秒后可重发" else "发送验证码")
                }
                if (form.message.isNotEmpty()) {
                    Text(form.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium)
                }
                if (!form.editable) LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("登录成功后才会替换本机账号。需要额外验证时，请在官方客户端处理。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = login::signIn, enabled = visible && form.canSignIn) { Text("登录") }
        },
        dismissButton = {
            TextButton(onClick = login::dismiss, enabled = form.step != MobileStep.SAVING) { Text("取消") }
        }
    )
}
