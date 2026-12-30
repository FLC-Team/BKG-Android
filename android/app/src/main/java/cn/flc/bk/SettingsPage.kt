package cn.flc.bk

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.lyrics.FloatingLyricsSettings
import cn.flc.bk.lyrics.LyricStyleButton
import cn.flc.bk.player.Playback
import cn.flc.bk.player.QueueRestore
import cn.flc.bk.player.playbackBoolean
import cn.flc.bk.player.queueRestore
import cn.flc.bk.widget.TileSettings
import cn.flc.bk.widget.WidgetSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A second window may mount during the write or rollback of an import. */
@Composable
private fun <T : Any> rememberPlaybackSetting(name: String, read: () -> T): MutableState<T?> {
    val saved = remember(name) { mutableStateOf<T?>(null) }
    LaunchedEffect(name) {
        saved.value = withContext(Dispatchers.IO) { importLock.withLock { read() } }
    }
    return saved
}

@Composable
private fun Preference(label: String, name: String, model: BrowseModel, default: Boolean = true, detail: String? = null) {
    val prefs = Catalog.prefs
    val scope = rememberCoroutineScope()
    fun read() = prefs.playbackBoolean(name, default)
    var enabled by rememberPlaybackSetting(name, ::read)
    val previous = enabled
    var saving by remember { mutableStateOf(false) }
    SettingsToggle(label, previous ?: default, previous != null && !saving, detail) { next ->
        if (saving || previous == null || next == previous) return@SettingsToggle
        saving = true
        scope.launch {
            // Complete the write and apply the result even if the settings page closes.
            withContext(NonCancellable) {
                val edit = withContext(Dispatchers.IO) {
                    savePlaybackSetting(previous, next, ::read) { prefs.commitChecked { putBoolean(name, it) } }
                }
                enabled = edit.value
                when (edit.result) {
                    RestoreResult.SAVED -> applyConfirmedPlaybackOptions()
                    RestoreResult.REVERTED -> model.notify("保存设置失败，仍使用原设置")
                    RestoreResult.INCOMPLETE -> model.notify("无法确认保存结果，请检查存储空间")
                    null -> model.notify("当前设置已变化，已刷新，请重新确认")
                }
                saving = false
            }
        }
    }
}

/** The activity and this switch observe the same confirmed value, independently of playback. */
@Composable
private fun AutoLyricsSwitch(label: String, model: BrowseModel) {
    val status = rememberAutoLyricsStatus()
    val checked = status == AutoLyricsStatus.ON
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val enabled = !busy && (checked || status == AutoLyricsStatus.OFF)
    SettingsToggle(label, checked, enabled, "仅在应用处于前台并正在播放时生效") { next ->
        if (!enabled || busy || next == checked) return@SettingsToggle
        busy = true
        scope.launch {
            withContext(NonCancellable) {
                val result = withContext(Dispatchers.IO) { autoLyricsPreference.save(checked, next) }
                when (result) {
                    RestoreResult.SAVED -> Unit
                    RestoreResult.REVERTED -> model.notify("保存设置失败，仍使用原设置")
                    RestoreResult.INCOMPLETE -> model.notify("无法确认保存结果，请检查存储空间")
                    null -> model.notify("当前设置已变化，请重新确认")
                }
                busy = false
            }
        }
    }
    if (status == AutoLyricsStatus.UNAVAILABLE) {
        TextButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                withContext(Dispatchers.IO) { autoLyricsPreference.load(retry = true) }
                busy = false
            }
        }) { Text("无法确认设置，重新读取") }
    }
}

/** Guest users can choose an account page for a future launch. Never redirect this window. */
@Composable
private fun StartupPagePreference(label: String, model: BrowseModel) {
    val scope = rememberCoroutineScope()
    val page by startupPreference.state.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(page == null) }
    LaunchedEffect(loading) {
        if (loading) {
            readStartupPage()
            loading = false
        }
    }

    val previous = page
    if (previous == null) {
        if (loading) Text("正在读取启动页面…", Modifier.padding(vertical = 16.dp))
        else TextButton({ loading = true }, enabled = !busy) { Text("无法确认启动页面，重新读取") }
        return
    }
    SettingsChoice(label, StartupPage.entries.map { it.title }, previous.ordinal,
        "下次启动时生效。“我喜欢”需要登录，未登录时打开推荐首页。“本机喜欢”只显示本机收藏。", !busy) { index ->
        val next = StartupPage.entries[index]
        if (busy || next == previous) return@SettingsChoice
        busy = true
        scope.launch {
            withContext(NonCancellable) {
                val result = withContext(Dispatchers.IO) { startupPreference.save(previous, next) }
                when (result) {
                    RestoreResult.SAVED -> Unit
                    RestoreResult.REVERTED -> model.notify("保存失败，仍使用原启动页面")
                    RestoreResult.INCOMPLETE -> model.notify("无法确认启动页面，请检查存储空间")
                    null -> model.notify("启动页面已变化，请重新确认")
                }
                busy = false
            }
        }
    }
}

/** Saving a startup option never reloads the current queue. Keep a failed choice available
 * for retry and roll back the in-memory preference exposed by a failed disk commit.
 */
@Composable
private fun QueueRestorePreference(model: BrowseModel) {
    val prefs = Catalog.prefs
    val scope = rememberCoroutineScope()
    var saved by rememberPlaybackSetting(QueueRestore.PREFERENCE, prefs::queueRestore)
    val previous = saved ?: return
    var choice by remember(previous) { mutableStateOf(previous) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    fun select(value: QueueRestore) {
        if (saving || value == previous && failure == null) return
        choice = value
        failure = null
        saving = true
        scope.launch {
            val edit = withContext(Dispatchers.IO + NonCancellable) {
                savePlaybackSetting(previous, value, prefs::queueRestore) { setting ->
                    prefs.commitChecked { putString(QueueRestore.PREFERENCE, setting.key) }
                }
            }
            saved = edit.value
            when (edit.result) {
                RestoreResult.SAVED -> Unit
                RestoreResult.REVERTED -> failure = "保存失败，仍使用原设置"
                RestoreResult.INCOMPLETE -> failure = "无法确认保存结果，请检查存储空间"
                null -> {
                    choice = edit.value
                    model.notify("队列恢复设置已变化，已刷新，请重新确认")
                }
            }
            saving = false
        }
    }

    SettingsChoice("启动时恢复", QueueRestore.entries.map { it.label }, previous.ordinal,
        when (previous) {
            QueueRestore.FULL -> "启动或切换账号时恢复上次的队列和进度，等待手动播放。"
            QueueRestore.QUEUE -> "启动或切换账号时保留队列和当前曲目，手动播放时从头开始。"
            QueueRestore.NONE -> "启动或切换账号时显示空队列。新队列确认后才会替换原记录。"
        },
        enabled = !saving
    ) { select(QueueRestore.entries[it]) }
    failure?.let { message ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("“${choice.label}”$message", Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
            TextButton({ select(choice) }) { Text("重试保存") }
        }
    }
}

@Composable
internal fun SettingsPage(
    model: BrowseModel, onTheme: () -> Unit, onSettingsVisible: (Boolean) -> Unit,
    railRequest: RailProfileRequest? = null, onRailTarget: (RailProfileTarget) -> Unit = {},
    home: @Composable (openProfile: () -> Unit, openSettings: () -> Unit) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val qualities = remember { qualityNames.keys.toList() }
    val labels = remember { qualityNames.values.toList() }
    val theme = LocalPalette.current
    val sky = remember(theme) { theme == palette(false) } && LocalAppBackground.current.image == null
    val startup by startupPreference.state.collectAsStateWithLifecycle()
    val updates = (context.applicationContext as BKApplication).updates
    val updateLabel by updates.label.collectAsStateWithLifecycle(null)
    val revision = model.preferenceTransfer.revision
    val preferred by Playback.quality.collectAsStateWithLifecycle()
    var notice by remember { mutableStateOf("") }
    SettingsList(model.signedIn, LocalSelectionBackEnabled.current && model.sheet == null,
        model.actions?.profile?.nickname ?: model.profile?.nickname, home,
        railRequest = railRequest, onRailTarget = onRailTarget,
        sky = sky, onSettingsVisible = onSettingsVisible, avatar = { AccountAvatar(model, Modifier.fillMaxSize()) }, value = {
            when (it) {
                SettingsGroup.Playback -> qualityNames[preferred]
                SettingsGroup.Startup -> startup?.title
                SettingsGroup.About -> updateLabel
                else -> null
            }
        }) { area ->
        when (area) {
            SettingsArea.Account -> AccountSection(model)
            SettingsArea.Quality -> {
                SettingsChoice(area.title, labels, qualities.indexOf(preferred), "实际音质由歌曲授权和可用音源决定") { i ->
                    scope.launch {
                        if (!Playback.chooseQuality(qualities[i])) model.notify("音质偏好保存失败，请重试")
                    }
                }
            }
            SettingsArea.Preload -> key(revision) {
                Preference(area.title, "preload", model)
                SettingsDivider()
                Preference("仅在非计费网络预加载在线歌曲", "unmeteredOnly", model)
                SettingsDivider()
                Preference("低电量或省电模式下暂停预加载", "saveBattery", model)
                PreloadStatus()
                Text(
                    "随机播放按以上设置查询曲风和情绪，仅使用公开曲库编号，不查询本地音乐和云盘文件。",
                    Modifier.padding(bottom = 14.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SettingsArea.BackgroundPlayback -> BackgroundPlaybackSettings()
            SettingsArea.Gestures -> GestureSettings()
            SettingsArea.Smooth -> key(revision) { Preference(area.title, "smooth", model) }
            SettingsArea.VolumeCurve -> key(revision) {
                Preference(area.title, "volumeCurveEnabled", model, default = false,
                    detail = "开启后低音量调节更细，播放器音量 50% 对应约 32.3% 的播放增益。关闭后恢复线性调节。")
            }
            SettingsArea.Playlist -> key(revision) {
                Preference(area.title, "enqueueFullPlaylist", model,
                    detail = "适用于歌单、“我喜欢”、日推和榜单。从点中的歌开始按原始曲序播放。倒序只影响显示，筛选不缩小队列。列表未载完时只点播单曲。")
            }
            SettingsArea.History -> HistoryPreference(model)
            SettingsArea.Previous -> key(revision) {
                Preference(area.title, "restartOnPreviousNearEnd", model, default = false)
            }
            SettingsArea.Gapless -> key(revision) {
                Preference(area.title, "gapless", model, default = false,
                    detail = "需开启预加载。无缝衔接时不叠加交叉淡化，手动切歌仍遵循平滑设置。")
            }
            SettingsArea.SkipTrailingSilence -> key(revision) {
                Preference(area.title, "skipTrailingSilence", model,
                    detail = "仅分析完整且可验证的本机音源。确认结尾无声时提前续播，无法确认时正常播放至结尾。")
            }
            SettingsArea.AutoLyrics -> AutoLyricsSwitch(area.title, model)
            SettingsArea.Startup -> StartupPagePreference(area.title, model)
            SettingsArea.Restore -> key(revision) { QueueRestorePreference(model) }
            SettingsArea.Lyrics -> {
                LyricStyleButton()
                SettingsDivider()
                SettingsLink("已保存的歌词") { model.savedLyricsOpen = true }
            }
            SettingsArea.Widget -> {
                WidgetSettings()
            }
            SettingsArea.Tile -> TileSettings(area.title)
            SettingsArea.Floating -> FloatingLyricsSettings()
            SettingsArea.Appearance -> Appearance(onTheme)
            SettingsArea.Privacy -> {
                Text("本机喜欢仅保存在应用内。本地音乐只保留文件引用。登录后的在线听歌记录默认同步，可在“播放偏好”中关闭。", fontSize = 14.sp)
                TextButton(model::clearHistory) { Text("清空搜索历史") }
            }
            SettingsArea.Snapshot -> StorageSettings(model)
            SettingsArea.Artwork -> ArtworkCacheSettings(model)
            SettingsArea.Backup -> BackupSection(model.preferenceTransfer)
            SettingsArea.Update -> UpdateSettings(updates)
            SettingsArea.About -> {
                val version = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
                SettingsLink("版权声明与开源许可", detail = "BetterKuGou Android  ·  $version") {
                    scope.launch {
                        notice = withContext(Dispatchers.IO) {
                            context.assets.list("notices").orEmpty().joinToString("\n\n") {
                                context.assets.open("notices/$it").bufferedReader().use { reader -> reader.readText() }
                            }
                        }
                    }
                }
            }
        }
    }
    if (notice.isNotEmpty()) PaneAlertDialog({ notice = "" }, title = { Text("版权声明与开源许可") },
        text = { Text(notice, Modifier.verticalScroll(rememberScrollState()), fontSize = 13.sp) },
        confirmButton = { TextButton({ notice = "" }) { Text("关闭") } })
}
