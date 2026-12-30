package cn.flc.bk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import cn.flc.bk.player.Track
import java.time.ZonedDateTime

internal sealed interface PlaylistPrompt {
    data object Create : PlaylistPrompt
    data object Favorite : PlaylistPrompt
    class Choose(val tracks: List<Track>) : PlaylistPrompt
    class Confirm(val change: PlaylistChange) : PlaylistPrompt
}

private fun NetworkCapabilities?.online() = this != null &&
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
    hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

/** Observe only while visible. The network also serves guest charts. On wake, take a new
 * clock and network sample before dispatching any recovered reads to this account.
 */
@Composable
internal fun AccountLibraryEffects(model: BrowseModel) {
    val context = LocalContext.current
    LifecycleStartEffect(model) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val handler = Handler(Looper.getMainLooper())
        var networkNow = cm?.activeNetwork
        var observing = true
        model.observeNetwork(cm?.getNetworkCapabilities(networkNow).online(), entering = true)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (observing) networkNow = network
            }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (observing && network == networkNow) model.observeNetwork(capabilities.online())
            }
            override fun onLost(network: Network) {
                if (observing && network == networkNow) {
                    networkNow = null
                    model.observeNetwork(false)
                }
            }
        }
        val subscribed = try {
            cm?.registerDefaultNetworkCallback(cb, handler)
            cm != null
        } catch (e: RuntimeException) {
            android.util.Log.w("Playlists", "network registration: ${e.javaClass.simpleName}")
            false
        }
        val midnight = object : Runnable {
            override fun run() {
                if (!observing) return
                handler.removeCallbacks(this)
                model.checkDay()
                handler.postDelayed(this, untilNextDay(ZonedDateTime.now()))
            }
        }
        val clock = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = midnight.run()
        }
        if (model.signedIn) {
            ContextCompat.registerReceiver(context, clock, IntentFilter().apply {
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            midnight.run()
        }
        onStopOrDispose {
            observing = false
            model.stopObserving()
            handler.removeCallbacks(midnight)
            if (model.signedIn) context.unregisterReceiver(clock)
            if (subscribed) cm?.unregisterNetworkCallback(cb)
        }
    }
}

@Composable
internal fun AccountStatus(model: BrowseModel, data: AccountMusic) {
    if (data.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
    if (model.disconnected) Text("当前离线，已保存的曲目仅供浏览")
    val pending = data.pending
    if (pending != null) {
        Text("待核对 · ${pending.type.text}。重新联网只读取结果，不会重复提交。")
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({ model.refreshLists() }, enabled = !data.busy) { Text("重新核对") }
            if (data.inspected) {
                TextButton(model::acknowledgeResult, enabled = !data.busy) { Text("已核对，保留云端现状") }
            }
        }
    }
    data.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
internal fun AccountHeader(model: BrowseModel) {
    val data = model.accountMusic ?: return
    Section("MY PLAYLISTS", "账号歌单", "刷新") { model.refreshLists() }
    AccountStatus(model, data)
    FilledTonalButton({ model.prompt = PlaylistPrompt.Create }, enabled = data.editable && !model.disconnected) {
        PageIcon(Icons.Default.Add, null, Modifier.padding(end = 4.dp))
        Text("新建歌单")
    }
}

internal fun LazyListScope.accountDirectory(model: BrowseModel) {
    val data = model.accountMusic ?: return
    val sections = listOf("created" to "自建歌单", "collected" to "收藏歌单", "unknown" to "其他歌单")
    for ((kind, name) in sections) {
        val entries = data.lists.filter { it.kind == kind }
        if (entries.isEmpty()) continue
        item { Section("PLAYLISTS", name) }
        items(entries, key = { "account:${it.listId}" }) { row ->
            CardRow(row.asCard()) { model.open(Sheet(Kind.USER, row.asCard())) }
        }
    }
    if (data.loaded && data.lists.none { it.kind != "favorite" }) item { Text("还没有其他歌单") }
}

@Composable
internal fun FavoriteHeader(model: BrowseModel, showHeading: Boolean = true) {
    val data = model.accountMusic ?: return
    if (showHeading) Section("MY FAVORITES", "我喜欢", "刷新") { model.refreshLists() }
    AccountStatus(model, data)
    if (data.loaded && data.favorite == null) {
        val entries = data.lists.filter { it.favoriteCandidate }
        Text(if (entries.isEmpty()) "暂未识别到可用的收藏歌单"
            else "选择此账号的收藏歌单。只绑定当前账号，不会添加本机歌曲。")
        entries.forEach { list ->
            TextButton({ model.refreshLists(list.listId) }, enabled = data.editable && !model.disconnected) {
                Text("${list.title} · ${list.listId}")
            }
        }
    }
    if (data.hearts.isNotEmpty() && !data.verified) Text("显示上次保存的收藏")
    if (data.verified && data.hearts.isEmpty() && !data.busy) Text("去搜索页找一首喜欢的歌")
}

@Composable
internal fun PlaylistActions(model: BrowseModel, value: Sheet) {
    val data = model.accountMusic ?: return
    if (value.kind != Kind.USER && value.kind != Kind.PLAYLIST) return
    val item = value.item
    val candidates = when (value.kind) {
        Kind.USER -> data.lists.filter { it.listId == item.id }
        else -> data.lists.filter { it.globalId == item.originId || it.globalId == item.id }
    }
    val row = candidates.singleOrNull()
    val enabled = data.editable && !model.disconnected && model.detail.error == null && !model.detail.loading
    if (row?.deletable == true && (value.kind == Kind.USER || row.kind == "collected")) {
        TextButton({ model.prompt = PlaylistPrompt.Confirm(PlaylistChange.Delete(row)) }, enabled = enabled) {
            Text(if (row.kind == "collected") "取消收藏" else "删除歌单")
        }
    }
    if (row?.kind == "collected" && publicPlaylistId(row.globalId)) {
        val source = if (value.kind == Kind.PLAYLIST) item else row.collectionSource()
        TextButton({ model.prompt = PlaylistPrompt.Confirm(PlaylistChange.Collect(source, row)) }, enabled = enabled) {
            Text("核对并补齐")
        }
    } else if (candidates.isEmpty() && value.kind == Kind.PLAYLIST) {
        TextButton({ model.prompt = PlaylistPrompt.Confirm(PlaylistChange.Collect(item)) }, enabled = enabled) {
            Text("收藏歌单")
        }
    } else if (candidates.size > 1) {
        Text("收藏来源重复，请核对账号歌单")
    }
}

private fun PlaylistChange.description() = when (this) {
    is PlaylistChange.Create -> "新建歌单" to name
    is PlaylistChange.Collect -> (if (target == null) "收藏歌单" else "核对并补齐") to
        ((if (target == null) "将「${source.title}」收藏到当前账号。" else "核对「${target.title}」与公开歌单。") +
            "仅在云端允许时向当前账号的收藏副本添加缺少的歌曲。跳过已有歌曲和受限条目，原歌单保持不变。")
    is PlaylistChange.Delete -> if (target.kind == "collected")
        "取消收藏" to "从当前账号移除「${target.title}」，原歌单保持不变。"
        else "删除歌单" to "将从当前账号删除自建歌单「${target.title}」。此操作不能撤销。"
    is PlaylistChange.Edit -> if (remove)
        "移除歌曲" to "从「${target.title}」移除选中的 ${tracks.size} 个条目？"
        else "添加歌曲" to "将 ${tracks.size} 首歌曲添加到「${target.title}」，已有歌曲会跳过。"
}

/** Dialogs belong to the current account's ViewModel so rotating cannot silently change the target. */
@Composable
internal fun PlaylistDialogs(model: BrowseModel) {
    val prompt = model.prompt ?: return
    val data = model.accountMusic ?: return
    val ready = data.editable && !model.disconnected
    val close: () -> Unit = { model.prompt = null }
    fun submit(change: PlaylistChange) {
        close()
        model.changePlaylist(change)
    }
    when (prompt) {
        PlaylistPrompt.Create -> {
            var name by remember(prompt) { mutableStateOf(model.listDraft) }
            var privateList by remember(prompt) { mutableStateOf(model.privateDraft) }
            PaneAlertDialog(close, scrollBody = true, title = { Text("新建歌单") }, text = {
                Column {
                    OutlinedTextField(name, { if (it.length <= 200) { name = it; model.listDraft = it } },
                        singleLine = true, isError = reservedPlaylistName(name), label = { Text("歌单名称") })
                    if (reservedPlaylistName(name)) {
                        Text("名称与系统收藏歌单相同，请换一个名称", color = MaterialTheme.colorScheme.error)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("仅自己可见", Modifier.weight(1f))
                        Switch(privateList, { privateList = it; model.privateDraft = it })
                    }
                }
            }, confirmButton = {
                TextButton({ submit(PlaylistChange.Create(name, privateList)) },
                    enabled = ready && name.isNotBlank() && !reservedPlaylistName(name)) {
                    Text("新建")
                }
            }, dismissButton = { TextButton(close) { Text("取消") } })
        }
        PlaylistPrompt.Favorite -> PaneAlertDialog(close, title = { Text("云端收藏") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FavoriteHeader(model)
                if (data.verified && data.editable && !model.disconnected) {
                    Text(if (data.favorite?.editable == true) "收藏已同步，请返回后再操作。" else "当前收藏歌单仅可浏览。")
                }
            }
        }, confirmButton = { TextButton(close) { Text("返回") } })
        is PlaylistPrompt.Choose -> PaneAlertDialog(close, title = { Text("添加到歌单") }, text = {
            val targets = data.lists.filter { it.editable }
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                item {
                    AccountStatus(model, data)
                    TextButton({ model.refreshLists() }, enabled = !data.busy) {
                        PageIcon(Icons.Default.Refresh, null, Modifier.padding(end = 4.dp))
                        Text("刷新目录")
                    }
                }
                if (targets.isEmpty() && data.loaded) item { Text("请先在账号歌单中新建一个歌单") }
                items(targets, key = { it.listId }) { list ->
                    TextButton({
                        model.prompt = PlaylistPrompt.Confirm(PlaylistChange.Edit(list, prompt.tracks, false))
                    }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text(list.title) }
                }
            }
        }, confirmButton = { TextButton(close) { Text("取消") } })
        is PlaylistPrompt.Confirm -> {
            val (title, body) = prompt.change.description()
            PaneAlertDialog(close, title = { Text(title) }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(body)
                    if (!ready) AccountStatus(model, data)
                }
            }, confirmButton = {
                TextButton({ submit(prompt.change) }, enabled = ready) { Text("确认") }
            }, dismissButton = { TextButton(close) { Text("取消") } })
        }
    }
}
