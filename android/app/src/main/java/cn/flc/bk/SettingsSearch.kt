package cn.flc.bk

import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/** Stable list anchors and a closed index of control names. Never index displayed values,
 * account details, search history, paths, imported names or lyric text.
 */
internal enum class SettingsArea(val title: String, private val labels: String) {
    Account("账号", "登录 · 扫码 · 手机短信验证码 · 设备注册"),
    Quality("在线播放首选音质", "标准 · 高品 · 无损 · 高解析"),
    Preload("预加载下一首", "非计费网络 · 流量 · 低电量 · 省电 · 随机播放"),
    BackgroundPlayback("后台播放", "播放偏好 · 蓝牙耳机 · 媒体键 · 突然暂停 · 播放中断 · 音频焦点 · 后台限制 · 电池优化 · 熄屏 · 锁屏"),
    Smooth("播放淡化与平滑切歌", "播放偏好"),
    Gestures("手势与触觉", "左右滑动 · 插播 · 灵敏度 · 振动 · 震动 · 线性马达 · 触感 · 快进 · 定时关闭"),
    VolumeCurve("音量曲线", "播放偏好 · 非线性音量曲线 · 低音量调节 · 播放增益"),
    Playlist("点歌时加入整个歌单", "整单播放 · 播放队列"),
    History("同步听歌记录到酷狗账号", "播放偏好 · 在线收听 · 历史上报"),
    Previous("剩余 10 秒内按上一首从头播放", "曲尾重播"),
    Gapless("自然续播优先无缝衔接", "连续播放 · 交叉淡化"),
    SkipTrailingSilence("智能跳过歌曲结尾无声", "曲尾静音 · 跳过静音 · 本机音源 · 提前续播"),
    AutoLyrics("闲置 60 秒自动展开歌词", "前台播放 · 自动打开全屏歌词 · 60秒 · 无操作"),
    Startup("启动页面", "默认页面 · 默认打开 · 推荐首页 · 我喜欢 · 账号收藏 · 本地音乐 · 本机喜欢"),
    Restore("启动时恢复", "播放队列 · 进度 · 启动恢复"),
    Lyrics("通用歌词样式", "播放页歌词 · 已保存的歌词 · 歌词库 · 歌词版本 · 歌词设置 · 字体 · 字号 · 行距 · 轮盘弧度 · 轮盘间距 · 轮盘开口方向 · 换句节奏 · 靠左 · 居中对齐 · 靠右 · 逐字高亮 · 翻译 · 音译 · 歌词分割 · 中文分词 · 显示脏词 · 敏感词过滤 · 星号遮盖"),
    Widget("桌面小组件", "系统集成 · 添加到桌面"),
    Tile("快捷设置磁贴", "系统集成 · 下拉面板 · 控制中心 · 播放暂停 · 取消等待 · 取消自动恢复 · BetterKuGou"),
    Floating("悬浮歌词", "系统集成 · 悬浮窗权限 · 字号 · 第二行 · 下一句 · 翻译 · 音译 · 配色 · 自定义文字颜色 · 已唱 · 未唱 · 高亮方式 · 跟随通用 · 逐字 · 整句 · 文字对齐 · 透明 · 拖动 · 找回 · 关闭悬浮歌词 · 暂停时隐藏 · 查看应用内歌词时隐藏 · 描边与阴影 · 描边宽度 · 跟随封面 · 自定义阴影颜色 · 阴影深度 · 阴影方向 · 阴影不透明度 · 阴影模糊半径"),
    Appearance("外观与主题", "配色 · 深色 · 浅色 · 跟随系统 · 封面取色 · 个人主题库 · 调整主题 · 编辑配色 · 导入主题 · 导出主题 · bk-theme.json · 自选背景 · 图片不透明度 · 组件底板不透明度 · 恢复默认"),
    Privacy("存储与隐私", "清空搜索历史"),
    Snapshot("离线歌单快照", "存储管理 · 清理列表"),
    Artwork("离线封面", "缓存 · 清理封面 · 存储 · 保存新封面 · 缓存上限 · 容量"),
    Backup("备份与诊断", "导出偏好 · 导入偏好 · 导入 PC 设置 · 电脑迁移 · 导出诊断"),
    Update("检查更新", "关于 · 应用更新 · 更新渠道 · 正式版 · 测试版 · 自动检查更新 · 自动下载更新包 · 安装更新 · 更新加速源 · 镜像 · GitHub · APK"),
    About("关于 BetterKuGou", "Android 版本 · 版权声明与开源许可");

    fun description(signedIn: Boolean, sdk: Int) = when (this) {
        Account -> if (signedIn) "切换账号 · 退出登录 · 个人资料" else labels
        Lyrics -> labels + (if (sdk >= 29) " · 简繁显示" else "") + if (sdk >= 31) " · 非当前行模糊" else ""
        Widget, Floating -> "桌面与歌词 · $labels"
        Tile -> "桌面与歌词 · $labels · " + if (sdk >= 33) "添加磁贴" else "手动添加磁贴"
        Appearance -> labels + if (sdk >= 31) " · 背景模糊" else ""
        else -> labels
    }
}

private val separators = Regex("""[\s\p{Z}]+""")

internal fun settingsMatches(query: String, signedIn: Boolean, sdk: Int): List<SettingsArea> {
    val words = query.trim().split(separators).filter { it.isNotEmpty() }
    return SettingsArea.entries.filter { section ->
        val text = section.title + " " + section.description(signedIn, sdk)
        words.all { text.contains(it, ignoreCase = true) }
    }
}

/** A separate dialog keeps the original list and any draft alive while typing or cancelling. */
@Composable
private fun SettingsLookup(signedIn: Boolean, close: () -> Unit, choose: (SettingsArea) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val results = remember(query, signedIn) { settingsMatches(query, signedIn, Build.VERSION.SDK_INT) }
    val input = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val scroll = rememberScrollState()
    LaunchedEffect(Unit) { input.requestFocus() }
    LaunchedEffect(query) { scroll.scrollTo(0) }
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.sizeIn(maxWidth = 560.dp, maxHeight = 660.dp),
        shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainerHigh, contentColor = colors.onSurface) {
        Column(Modifier.fillMaxWidth().onPreviewKeyEvent {
            if (it.key != Key.Escape) return@onPreviewKeyEvent false
            if (it.type == KeyEventType.KeyUp && !it.nativeKeyEvent.isCanceled) close()
            true
        }.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(query, { query = it }, Modifier.weight(1f).focusRequester(input),
                    singleLine = true, label = { Text("搜索设置") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    trailingIcon = {
                        if (query.isNotEmpty()) IconButton({ query = ""; input.requestFocus() }) {
                            PageIcon(Icons.Default.Clear, "清空设置搜索")
                        }
                    })
                TextButton(close, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("取消") }
            }
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll)) {
                Text(when {
                    query.isBlank() -> "按分区查找"
                    results.isEmpty() -> "没有匹配的设置，试试“音质”或“歌词”。"
                    else -> "找到 ${results.size} 个分区"
                }, Modifier.padding(vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall)
                results.forEach { section ->
                    key(section) {
                        Column(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            .clickable(role = Role.Button) { choose(section) }.padding(vertical = 8.dp)) {
                            Text(section.title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                            Text(section.description(signedIn, Build.VERSION.SDK_INT),
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurface.copy(alpha = .8f))
                        }
                    }
                }
            }
        }
    }
}

/** Floating windows can receive a smaller IME inset than the part of the dialog covered on
 * screen. Intersect the actual window with the host's visible frame, so an already resized
 * dialog (including one constrained to a fold pane) never loses a second keyboard height.
 */
@Composable
private fun searchBottomPadding(host: View, hostInsets: WindowInsets): PaddingValues {
    val dialog = LocalView.current
    val density = LocalDensity.current
    val hostBottom = hostInsets.getBottom(density)
    var overlap by remember(host, dialog) { mutableIntStateOf(0) }
    DisposableEffect(host, dialog, hostBottom) {
        val frame = Rect()
        val point = IntArray(2)
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (host.height > 0 && dialog.height > 0) {
                host.getWindowVisibleDisplayFrame(frame)
                host.getLocationOnScreen(point)
                val limit = point[1] + host.height - hostBottom
                val bottom = if (frame.isEmpty) limit else minOf(limit, frame.bottom)
                dialog.getLocationOnScreen(point)
                overlap = (point[1] + dialog.height - bottom).coerceIn(0, dialog.height)
            }
        }
        val activityTree = host.viewTreeObserver
        val dialogTree = dialog.viewTreeObserver
        activityTree.addOnGlobalLayoutListener(listener)
        dialogTree.addOnGlobalLayoutListener(listener)
        listener.onGlobalLayout()
        onDispose {
            if (activityTree.isAlive) activityTree.removeOnGlobalLayoutListener(listener)
            if (dialogTree.isAlive) dialogTree.removeOnGlobalLayoutListener(listener)
        }
    }
    return PaddingValues(bottom = with(density) { overlap.toDp() })
}

internal enum class RailProfileTarget { Mine, Account, Settings }

/** Each tap is a separate request, even when returning to the same menu from a child page. */
internal class RailProfileRequest(val target: RailProfileTarget)

/** One active group at a time. A search result has its own scroll state, so searching
 * repeatedly never loses the original menu or the user's position inside a group.
 */
@Composable
internal fun SettingsList(
    signedIn: Boolean, backEnabled: Boolean, nickname: String? = null,
    home: @Composable (openProfile: () -> Unit, openSettings: () -> Unit) -> Unit,
    menuPosition: LazyListState = rememberLazyListState(),
    onSettingsVisible: (Boolean) -> Unit = {},
    sky: Boolean = false, avatar: @Composable () -> Unit = {}, value: (SettingsGroup) -> String? = { null },
    railRequest: RailProfileRequest? = null, onRailTarget: (RailProfileTarget) -> Unit = {},
    content: @Composable (SettingsArea) -> Unit
) {
    // Reset on a new tap only. Clearing the request preserves internal navigation, and
    // activity recreation restores the saved subpage without replaying an old tap.
    var applied by remember { mutableStateOf(railRequest) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var menuOpen by rememberSaveable { mutableStateOf(railRequest?.target == RailProfileTarget.Settings) }
    var section by rememberSaveable {
        mutableStateOf(SettingsGroup.Profile.takeIf { railRequest?.target == RailProfileTarget.Account })
    }
    var jump by rememberSaveable { mutableStateOf<SettingsArea?>(null) }
    // Back handlers and animated outgoing pages retain references to these states.
    // Update them in place so a prior handler never writes into a detached subpage.
    if (railRequest != null && railRequest !== applied) {
        applied = railRequest
        searching = false
        menuOpen = railRequest.target == RailProfileTarget.Settings
        section = SettingsGroup.Profile.takeIf { railRequest.target == RailProfileTarget.Account }
        jump = null
        if (menuOpen) SideEffect { menuPosition.requestScrollToItem(0) }
    }
    // Keep both scroll owners in stable slots while the destination changes inside the themed pane.
    val normal = rememberSaveable(applied, section, saver = LazyListState.Saver) { LazyListState() }
    val result = rememberSaveable(applied, jump, saver = LazyListState.Saver) {
        LazyListState(jump?.let { it.group.controls.indexOf(it) } ?: 0)
    }
    fun restore() {
        when {
            jump != null -> jump = null
            section != null -> section = null
            else -> menuOpen = false
        }
    }
    fun locate(area: SettingsArea) {
        if (!searching) return
        searching = false
        // A repeated hit retains its LazyListState. Explicitly bring the row back into
        // view without moving the underlying menu or the original group scroll anchor.
        if (jump == area) result.requestScrollToItem(area.group.controls.indexOf(area))
        else jump = area
    }
    SettingsSurface(sky) {
        val target = jump
        val group = target?.group ?: section
        val root = !menuOpen && group == null
        val railTarget = when {
            root -> RailProfileTarget.Mine
            !menuOpen && target == null && group == SettingsGroup.Profile -> RailProfileTarget.Account
            else -> RailProfileTarget.Settings
        }
        LaunchedEffect(applied, railTarget) { onRailTarget(railTarget) }
        val list = if (target == null) normal else result
        // Release the phone navigation bar even when the entire account pane leaves composition.
        if (!root) DisposableEffect(onSettingsVisible) {
            onSettingsVisible(true)
            onDispose { onSettingsVisible(false) }
        }
        BackHandler(!searching && !root && backEnabled, ::restore)
        val destination = if (root) 0 else if (group == null) 1 else group.ordinal + 2
        PageElements(destination, backEnabled, Modifier.widthIn(max = 900.dp)
            .fillMaxSize(), inherit = root) {
            Column(Modifier.align(Alignment.TopCenter).widthIn(max = if (group == null) 900.dp else 720.dp).fillMaxSize()) {
                val style = LocalDesktopStyle.current
                if (!root) Row(Modifier.fillMaxWidth().padding(end = 4.dp)
                    .heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(::restore) {
                        Icon(SettingsIcons.back, when {
                            target != null -> "返回原位"
                            section != null && menuOpen -> "返回设置"
                            else -> "返回我的"
                        }, Modifier.size(22.dp).settingsBackGlyph())
                    }
                    Text(group?.title ?: "设置", Modifier.weight(1f).wrapContentWidth(Alignment.Start)
                        .semantics { heading() }.settingTitle(group),
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontSize = style.fontSize("lg", 18), lineHeight = style.lineHeight("lg", 26)),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton({ searching = true }) { PageSearchIcon("搜索设置") }
                }
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    if (root) home({ section = SettingsGroup.Profile }, { menuOpen = true })
                    else if (group == null) CompositionLocalProvider(LocalPageSurface provides settingsPanelColor) {
                        SettingsMenu(menuPosition, signedIn, nickname, avatar, value) { section = it }
                    }
                    else RevealColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(11.dp, 10.dp)) {
                        items(group.controls, key = { it.name }) { area ->
                            SettingsPanel(area, area == target) { content(area) }
                        }
                    }
                }
            }
        }
    }
    if (!searching) return
    val host = LocalView.current.rootView
    val hostInsets = WindowInsets.safeDrawing
    PaneDialog(onDismissRequest = { searching = false },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { searching = false } })
            Box(Modifier.fillMaxSize().padding(searchBottomPadding(host, hostInsets))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                .padding(horizontal = 16.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
                SettingsLookup(signedIn, { searching = false }, ::locate)
            }
        }
    }
}
