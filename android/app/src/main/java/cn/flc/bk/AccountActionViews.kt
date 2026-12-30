package cn.flc.bk

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import uniffi.bk_core.CollectionInfo

private val sexOptions = linkedMapOf("2" to "保密", "1" to "男", "0" to "女")

@Composable
internal fun AccountOptions(model: BrowseModel) {
    val actions = model.actions ?: return
    TextButton({
        actions.editing = true
        model.accountAction { loadProfile() }
    }, enabled = !actions.busy) {
        Text(if (actions.pendingProfile == null) "编辑个人资料" else "核对上次资料修改")
    }
    if (actions.pendingFollow != null) VerifyFollow(model)
}

@Composable
internal fun VerifyFollow(model: BrowseModel) {
    val actions = model.actions ?: return
    val check = actions.pendingFollow ?: return
    if (actions.canAccept(check)) {
        val artist = actions.followed.cards.singleOrNull { it.id == check.artist }
        Text("上次${if (check.follow) "关注" else "取消关注"}未得到确认。云端当前" +
            if (artist == null) "未关注该歌手。" else "仍关注 ${artist.title}。",
            style = MaterialTheme.typography.bodySmall)
        TextButton({ model.accountAction { accept(check) } }) { Text("保留云端现状") }
    } else {
        Text("有关注操作待核对，刷新不会重新提交。", style = MaterialTheme.typography.bodySmall)
    }
    TextButton(model::loadFollowed, enabled = !actions.busy && !model.disconnected) { Text("重新核对关注列表") }
}

@Composable
internal fun ArtistFollow(model: BrowseModel, artist: CollectionInfo) {
    val actions = model.actions ?: return
    if (!safeId(artist.id)) return
    val result = actions.followed
    LaunchedEffect(artist.id, model.disconnected, actions.busy) {
        if (!actions.busy && !model.disconnected && result.page == 0 && result.error == null) model.loadFollowed()
    }
    if (actions.pendingFollow != null) {
        VerifyFollow(model)
        return
    }
    if (result.error != null || result.page == 0) {
        result.error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        TextButton(model::loadFollowed, enabled = !actions.busy && !model.disconnected) {
            Text(if (result.loading) "正在读取关注状态…" else "查看关注状态")
        }
        return
    }
    val following = result.cards.any { it.id == artist.id }
    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton(
            { actions.pendingArtist = FollowChoice(artist, !following) },
            enabled = !actions.busy && !model.disconnected
        ) { Text(if (following) "已关注" else "关注歌手") }
        if (model.disconnected) Text("离线", Modifier.padding(start = 10.dp))
        else TextButton(model::loadFollowed, enabled = !actions.busy) { Text("刷新关注状态") }
    }
}

@Composable
internal fun AccountActionDialogs(model: BrowseModel) {
    val actions = model.actions ?: return
    actions.pendingArtist?.let { choice ->
        val verb = if (choice.follow) "关注" else "取消关注"
        PaneAlertDialog(
            onDismissRequest = { actions.pendingArtist = null },
            scrollBody = true,
            title = { Text("$verb ${choice.artist.title}？") },
            text = { Text("这会更新当前酷狗账号的关注列表。") },
            confirmButton = {
                TextButton({
                    actions.pendingArtist = null
                    model.accountAction { changeFollow(choice.artist.id, choice.follow) }
                }, enabled = !actions.busy && !model.disconnected) { Text(verb) }
            },
            dismissButton = { TextButton({ actions.pendingArtist = null }) { Text("返回") } }
        )
    }
    if (actions.editing) ProfileEditor(model, actions)
}

/** A draft belongs to the active ViewModel and never enters saved instance state or a backup. */
@Composable
private fun ProfileEditor(model: BrowseModel, actions: AccountActions) {
    var confirmDiscard by remember { mutableStateOf(false) }
    val current = actions.profile
    val draft = actions.draft
    val receipt = actions.pendingProfile
    val enabled = !actions.busy && receipt == null && !actions.conflict
    val online = !actions.busy && !model.disconnected
    val problem = if (current != null && draft != null) draft.diff(current).error() else null
    fun close() {
        if (actions.busy) return
        if (actions.changed) confirmDiscard = true else actions.editing = false
    }
    PaneAlertDialog(
        onDismissRequest = ::close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("个人资料") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (actions.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                actions.profileProblem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (model.disconnected) Text("当前离线，联网后可核对资料。")
                if (current != null && draft != null) {
                    if (actions.conflict || receipt != null && actions.canAccept(receipt)) {
                        Text("云端当前资料", style = MaterialTheme.typography.titleSmall)
                        Text(listOf(current.nickname,
                            if (current.signatureKnown) current.signature.ifEmpty { "无签名" } else "未提供签名",
                            sexOptions[current.sex] ?: "未提供性别",
                            if (current.birthdayKnown) current.birthday.ifEmpty { "生日未填写" } else "未提供生日"
                        ).joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
                        if (receipt != null) {
                            TextButton({ model.accountAction { accept(receipt) } }) { Text("保留云端现状，继续编辑") }
                        } else {
                            Text("其他设备已修改资料。下方为本机草稿，保留后仍需手动保存。")
                            TextButton({ actions.resolveConflict(false) }, enabled = !actions.busy) { Text("采用云端资料") }
                            TextButton({ actions.resolveConflict(true) }, enabled = !actions.busy) { Text("保留本机草稿") }
                        }
                    }
                    OutlinedTextField(draft.nickname, { actions.edit(draft.copy(nickname = it)) },
                        enabled = enabled, singleLine = true, label = { Text("昵称") })
                    OutlinedTextField(draft.signature, { actions.edit(draft.copy(signature = it)) },
                        enabled = enabled, maxLines = 4, label = { Text("个性签名") })
                    Text("性别", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        sexOptions.forEach { (value, label) ->
                            FilterChip(draft.sex == value, { actions.edit(draft.copy(sex = value)) },
                                label = { Text(label) }, enabled = enabled)
                        }
                    }
                    OutlinedTextField(draft.birthday, { actions.edit(draft.copy(birthday = it)) },
                        enabled = enabled, singleLine = true, label = { Text("生日") },
                        placeholder = { Text("YYYY-MM-DD") })
                    Text("只提交已修改的字段。清空签名或生日后保存，会同步清空云端对应内容。",
                        style = MaterialTheme.typography.bodySmall)
                    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                if (receipt != null || current == null || actions.profileProblem != null) {
                    TextButton({ model.accountAction { loadProfile() } }, enabled = online) { Text("重新读取云端资料") }
                }
            }
        },
        confirmButton = {
            TextButton({ model.accountAction { saveProfile() } },
                enabled = enabled && online && actions.changed && problem == null) { Text("保存到账号") }
        },
        dismissButton = { TextButton(::close, enabled = !actions.busy) { Text("关闭") } }
    )
    if (confirmDiscard) PaneAlertDialog(
        onDismissRequest = { confirmDiscard = false },
        warning = true,
        title = { Text("放弃未保存的修改？") },
        confirmButton = { TextButton(actions::discard) { Text("放弃修改") } },
        dismissButton = { TextButton({ confirmDiscard = false }) { Text("继续编辑") } }
    )
}
