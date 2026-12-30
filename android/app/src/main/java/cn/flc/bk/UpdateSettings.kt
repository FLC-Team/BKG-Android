package cn.flc.bk

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date

/** Keep update work alive outside this page. Only a foreground user action can open the APK. */
@Composable
internal fun UpdateSettings(updates: AppUpdates) {
    val state by updates.state.collectAsStateWithLifecycle()
    val options = state.options
    val operation = state.operation
    val taskId = state.taskId
    val checking = operation == UpdateOperation.CHECK
    if (options == null) {
        SettingsLink("检查更新", detail = state.preferenceError ?: "正在读取更新设置…",
            enabled = !state.saving, open = updates::start)
        return
    }
    val available = state.release
    val last = remember(state.checkedAt, state.result?.mirror) {
        state.checkedAt?.let {
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it))
            val source = if (state.result?.mirror == true) "镜像" else "GitHub"
            "上次检查 $date · $source"
        }
    }
    val ready = !state.saving
    val idle = operation == null && ready
    val result = when {
        checking -> "正在检查更新…"
        state.error != null -> state.error
        state.message != null -> state.message
        available != null -> null
        state.result?.channelEmpty == true -> "所选渠道暂无已发布版本"
        state.result != null -> "当前已是所选渠道的最新版本"
        else -> null
    }
    SettingsLink(if (checking) "取消检查" else "检查更新",
        detail = listOfNotNull("当前版本 ${updates.version}", last).joinToString("\n"),
        enabled = idle || checking) {
        if (checking) updates.cancel(taskId) else updates.checkNow()
    }
    if (result != null) Text(result, Modifier.padding(bottom = 10.dp),
        color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.bodyMedium)
    if (available != null && !checking) UpdateCandidate(updates, state, available)
    SettingsDivider()
    SettingsChoice("更新渠道", listOf("正式版", "测试版"), if (options.beta) 1 else 0,
        when {
            options.beta -> "同时接收正式版和预发布版"
            '-' in updates.version -> "当前为预发布版。如需接收后续预发布版，请选择测试版。"
            else -> "只接收正式发布的版本"
        }, enabled = ready) { updates.save(options, options.copy(beta = it == 1)) }
    SettingsDivider()
    SettingsToggle("自动检查更新", options.autoCheck, ready, "启动 10 秒后检查，之后每 24 小时检查一次") {
        updates.save(options, options.copy(autoCheck = it))
    }
    SettingsDivider()
    SettingsToggle("自动下载更新包", options.autoDownload, ready, "可能使用移动数据。下载完成后仍需手动确认安装。") {
        updates.save(options, options.copy(autoDownload = it))
    }
    SettingsDivider()
    var editMirror by remember(options.mirror) { mutableStateOf(false) }
    SettingsLink("更新加速源", if (options.mirror == DEFAULT_UPDATE_MIRROR) "默认" else "自定义",
        "优先连接 GitHub，失败时尝试 ${options.mirror}", enabled = ready) { editMirror = true }
    if (editMirror) MirrorDialog(options.mirror, { editMirror = false }) {
        editMirror = false
        updates.save(options, options.copy(mirror = it))
    }
    state.preferenceError?.let {
        Text(it, Modifier.padding(bottom = 10.dp), color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun UpdateCandidate(updates: AppUpdates, state: UpdateState, release: UpdateRelease) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var installing by remember(release, state.file) { mutableStateOf(false) }
    var notes by remember(release) { mutableStateOf(false) }
    val asset = release.asset
    SettingsDivider()
    val detail = if (asset == null) "暂无适合本机的安装包" else {
        val arch = asset.name.removePrefix("BetterKuGou-Android-${release.version}-").removeSuffix(".apk")
        listOfNotNull(if (release.prerelease) "预发布版" else "正式版", arch, qualitySize(asset.size)).joinToString(" · ")
    }
    SettingsLink("发现新版本 ${release.version}", "更新说明", detail) { notes = true }
    if (asset != null) {
        val idle = state.operation == null && !state.saving
        when (state.operation) {
            UpdateOperation.DOWNLOAD -> {
                val fraction = (state.received.toFloat() / asset.size).coerceIn(0f, 1f)
                if (state.received > 0) LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                SettingsLink("取消下载", detail = if (state.received == 0L) "正在核对发布信息和更新包…"
                    else "正在下载 · ${(fraction * 100).toInt()}%") { updates.cancel(state.taskId) }
            }
            UpdateOperation.INSTALL -> SettingsLink("取消校验", detail = "正在复验安装包…") { updates.cancel(state.taskId) }
            else -> if (state.file == null) {
                SettingsLink("下载更新包", enabled = idle) { updates.downloadNow(release) }
            } else {
                SettingsLink("安装更新", detail = "更新包已校验，等待手动安装",
                    enabled = idle && context is Activity) { installing = true }
            }
        }
        if (installing && idle && context is Activity) PaneAlertDialog({ installing = false },
            title = { Text("安装 ${release.version}？") },
            scrollBody = true,
            text = { Text("将再次校验安装包，然后打开系统安装界面。如系统要求授权，请允许此应用安装更新，返回后再次点击安装。") },
            confirmButton = { TextButton({
                installing = false
                updates.install(release, context, scope)
            }) { Text("确认安装") } },
            dismissButton = { TextButton({ installing = false }) { Text("取消") } })
    }
    if (notes) PaneAlertDialog({ notes = false },
        title = { Text("更新说明 · ${release.version}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (release.publishedAt.isNotBlank()) Text(release.publishedAt.take(10), style = MaterialTheme.typography.labelMedium)
                Text(release.notes.ifBlank { "此版本未附更新说明。" }, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { TextButton({
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.pageUrl)))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(context, "没有可用的浏览器", Toast.LENGTH_SHORT).show()
            } catch (e: SecurityException) {
                Toast.makeText(context, "系统不允许打开发布页", Toast.LENGTH_SHORT).show()
            }
        }) { Text("打开 GitHub 发布页") } },
        dismissButton = { TextButton({ notes = false }) { Text("关闭") } })
}

/** Editing a confirmed address revokes that confirmation. Never pass free text to the network. */
@Composable
private fun MirrorDialog(saved: String, close: () -> Unit, save: (String) -> Unit) {
    var input by remember { mutableStateOf(saved) }
    var review by remember { mutableStateOf<String?>(null) }
    val prefix = remember(input) { normalizeUpdateMirror(input) }
    val candidate = review
    PaneAlertDialog(close,
        title = { Text(if (candidate == null) "更新加速源" else "信任这个加速源？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (candidate == null) {
                    OutlinedTextField(input, { input = it.take(2048) }, Modifier.fillMaxWidth(),
                        label = { Text("HTTPS 地址前缀") }, singleLine = true, isError = prefix == null)
                    Text(if (prefix == null) "请输入公网 HTTPS 域名，不含账号、查询参数或片段。"
                        else "加速源需支持在该地址后拼接完整的 GitHub 地址。")
                    TextButton({ input = DEFAULT_UPDATE_MIRROR }) { Text("恢复默认地址") }
                } else {
                    Text(candidate, color = MaterialTheme.colorScheme.primary)
                    Text("GitHub 连接失败时，此服务会收到发布列表或安装包的请求地址和你的 IP。安装包摘要仍须从 GitHub 官方获取。")
                }
            }
        },
        confirmButton = { TextButton({
            if (candidate != null) save(candidate)
            else if (prefix == DEFAULT_UPDATE_MIRROR) save(prefix)
            else review = prefix
        }, enabled = prefix != null && prefix != saved) {
            Text(when {
                candidate != null -> "确认并使用"
                prefix == DEFAULT_UPDATE_MIRROR -> "保存"
                else -> "继续"
            })
        } },
        dismissButton = { TextButton({ if (candidate == null) close() else review = null }) {
            Text(if (candidate == null) "取消" else "返回编辑")
        } })
}
