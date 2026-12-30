package cn.flc.bk

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Keep search, back navigation and the menu on the same list of destinations. */
internal enum class SettingsGroup(val title: String, val summary: String, val icon: ImageVector,
                                  vararg val controls: SettingsArea) {
    Profile("账号与登录", "个人资料与账号管理", Icons.Default.Person, SettingsArea.Account),
    Playback("播放偏好", "音质、预加载与切歌", SettingsIcons.play,
        SettingsArea.Quality, SettingsArea.Preload, SettingsArea.BackgroundPlayback,
        SettingsArea.Smooth, SettingsArea.VolumeCurve, SettingsArea.Gapless, SettingsArea.Gestures,
        SettingsArea.SkipTrailingSilence, SettingsArea.Previous, SettingsArea.Playlist, SettingsArea.History),
    Lyrics("播放页歌词", "样式、自动展开与歌词库", SettingsIcons.lyrics, SettingsArea.Lyrics, SettingsArea.AutoLyrics),
    Appearance("外观与主题", "配色、背景与主题库", SettingsIcons.appearance, SettingsArea.Appearance),
    Startup("启动与恢复", "默认页面与队列恢复", SettingsIcons.startup, SettingsArea.Startup, SettingsArea.Restore),
    Desktop("桌面与歌词", "悬浮歌词、小组件与快捷磁贴", SettingsIcons.desktop,
        SettingsArea.Floating, SettingsArea.Widget, SettingsArea.Tile),
    Storage("存储与隐私", "搜索历史、离线歌单与封面", SettingsIcons.privacy,
        SettingsArea.Privacy, SettingsArea.Snapshot, SettingsArea.Artwork),
    Transfer("备份与诊断", "迁移偏好与导出诊断", SettingsIcons.backup, SettingsArea.Backup),
    About("关于", "检查更新与开源许可", SettingsIcons.about, SettingsArea.Update, SettingsArea.About)
}

internal val SettingsArea.group: SettingsGroup get() = SettingsGroup.entries.single { this in it.controls }

/** A persistent parent action is available even when the music shelf is deeply scrolled. */
@Composable
internal fun MusicBackBar(
    back: () -> Unit, search: () -> Unit, favorites: Boolean = false, refresh: (() -> Unit)? = null,
    top: (() -> Unit)? = null
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { PageIcon(Icons.AutoMirrored.Filled.ArrowBack, "返回我的") }
        Text(if (favorites) "我喜欢" else "我的音乐",
            Modifier.weight(1f).songTopTitle(top).heightIn(min = 48.dp).wrapContentSize()
                .semantics { heading() }.favoriteTitle(favorites),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (refresh != null) IconButton(refresh) { PageIcon(Icons.Default.Refresh, "刷新") }
        IconButton(search) { PageSearchIcon() }
    }
}

@Composable
internal fun SettingsMenu(
    position: LazyListState, signedIn: Boolean, nickname: String?, avatar: @Composable () -> Unit,
    value: (SettingsGroup) -> String?, open: (SettingsGroup) -> Unit
) {
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val colors = MaterialTheme.colorScheme
    val label = MaterialTheme.typography.bodyLarge.copy(fontSize = LocalDesktopStyle.current.fontSize("base", 15))
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = if (maxWidth >= 610.dp * scale) 2 else 1
        val showValues = maxWidth / columns >= 300.dp * scale
        val groups = SettingsGroup.entries.filterNot { it == SettingsGroup.Profile }.chunked(columns)
        RevealColumn(Modifier.fillMaxSize(), position, contentPadding = PaddingValues(bottom = 20.dp)) {
            item("account") {
                Row(Modifier.fillMaxWidth().padding(bottom = 11.dp).scrollReveal().background(settingsPanelColor)
                    .clickable(role = Role.Button) { open(SettingsGroup.Profile) }
                    .heightIn(min = 72.dp).padding(horizontal = 17.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(46.dp).clip(CircleShape)) { avatar() }
                    Column(Modifier.weight(1f).padding(start = 18.dp, end = 8.dp)) {
                        Text(nickname?.takeIf { signedIn && it.isNotBlank() } ?: if (signedIn) "已登录" else "访客",
                            style = label, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (signedIn) "个人资料、账号管理与切换账号" else "本机授权、扫码、短信登录与设备注册",
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    SettingsChevron()
                }
            }
            items(groups.size, key = { groups[it].first().name }) { i ->
                val split = groups[i].first() == SettingsGroup.Desktop || groups[i].first() == SettingsGroup.Transfer
                Row(Modifier.fillMaxWidth().padding(top = if (split) 11.dp else 0.dp).scrollReveal(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    groups[i].forEach { group ->
                        Column(Modifier.weight(1f).background(settingsPanelColor)) {
                            if (i > 0 && !split) SettingsDivider(Modifier.padding(start = 26.dp, end = 12.dp))
                            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { open(group) }
                                .heightIn(min = 56.dp).padding(start = 21.dp, end = 17.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(group.icon, null, Modifier.size(22.dp))
                                Text(group.title, Modifier.weight(1f).padding(start = 16.dp, end = 8.dp)
                                    .wrapContentWidth(Alignment.Start).settingTitle(group), style = label)
                                if (showValues) value(group)?.let {
                                    Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                }
                                Box(Modifier.semantics { text = AnnotatedString(group.summary) }) { SettingsChevron() }
                            }
                        }
                    }
                }
            }
        }
    }
}
