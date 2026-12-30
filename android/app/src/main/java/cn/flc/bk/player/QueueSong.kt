package cn.flc.bk.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.flc.bk.IconButton
import cn.flc.bk.ActionIcons
import cn.flc.bk.ActionSheet
import cn.flc.bk.Cover
import cn.flc.bk.MenuAction
import cn.flc.bk.MenuCard
import cn.flc.bk.MenuGrid
import cn.flc.bk.MenuIcons
import cn.flc.bk.MenuRow
import cn.flc.bk.SettingsIcons
import cn.flc.bk.SongArtist
import cn.flc.bk.SongDuration
import cn.flc.bk.SongTitle
import cn.flc.bk.rowMenuClick
import cn.flc.bk.shareText
import cn.flc.bk.songMenuInput
import cn.flc.bk.vipBadge

/** Popup animation and accessibility services may retain callbacks after a row changes.
 * Only a click on the same open menu may submit a command, once.
 */
private class QueueMenu {
    var token by mutableStateOf<Any?>(null)
    var retired = false
    fun open() { if (!retired) token = Any() }
    fun close() { token = null }
    fun take(expected: Any?): Boolean {
        if (retired || expected == null || expected !== token) return false
        close()
        return true
    }
}

/** The FIFO preview and main table activate the same occurrence. Reset an open popup on
 * every structural change, including a priority consuming its turn while the menu is open.
 */
@Composable
internal fun QueueSong(
    row: QueueRow, current: Boolean, priorities: QueuePriorities, context: Any,
    dispatch: (QueueRow, QueueAction) -> Unit, library: QueueLibrary,
    onArtist: ((QueueRow, SongArtist) -> Unit)?, onFindTitle: ((QueueRow) -> Boolean)?,
    onShare: ((QueueRow) -> Boolean)?, priorityEntry: Boolean, compact: Boolean, modifier: Modifier,
    moveUp: (() -> Unit)? = null, moveDown: (() -> Unit)? = null, touch: QueueTouch? = null
) {
    val active = LocalQueueActive.current
    val song = row.song
    val number = row.index + 1
    val palette = MaterialTheme.colorScheme
    val shown = if (active) library.state(song) else QueueMembership()
    val credits = remember(song, onArtist != null) { if (onArtist == null) emptyList() else song.playerArtists() }
    val actions = remember(shown) { QueueLibraryAction.entries.filter(shown::allows) }
    val searchable = remember(song, onFindTitle != null) { onFindTitle != null && song.queueSearchTitle() != null }
    val shareable = remember(song, onShare != null) { onShare != null && song.shareText() != null }
    val menu = remember(context, active, row, shown, searchable, shareable) { QueueMenu() }
    DisposableEffect(menu) { onDispose { menu.retired = true } }
    val token = menu.token
    val priority = priorities.number(row)
    val priorityLabel = priorities.actionLabel(row)
    val change = if (priorities.queued(row)) QueueAction.Cancel else QueueAction.Enqueue
    fun act(action: QueueAction) {
        if (menu.retired || !active) return
        menu.close()
        dispatch(row, action)
    }
    fun collect(action: QueueLibraryAction): Boolean {
        if (menu.retired || !active) return false
        menu.close()
        return library.act(row, shown, action)
    }
    val host = LocalView.current
    fun findTitle() = active && !menu.retired && menu.token == null && onFindTitle?.invoke(row) == true
    fun share() = active && !menu.retired && menu.token == null && onShare?.invoke(row) == true
    val target = if (current) palette.primary.copy(alpha = .10f) else Color.Transparent
    val background = if (LocalPlayerMotion.current) animateColorAsState(target, label = "queue selection").value else target
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(background)
            .semantics {
                selected = current
                customActions = if (!active) emptyList() else listOfNotNull(
                    CustomAccessibilityAction(priorityLabel) { act(change); true },
                    moveUp?.let { CustomAccessibilityAction("向上移动") { it(); true } },
                    moveDown?.let { CustomAccessibilityAction("向下移动") { it(); true } },
                    if (searchable) CustomAccessibilityAction(FIND_PLAYER_TITLE) {
                        host.hasWindowFocus() && findTitle()
                    } else null,
                    if (shareable) CustomAccessibilityAction("分享歌曲信息") {
                        host.hasWindowFocus() && share()
                    } else null,
                    CustomAccessibilityAction("歌曲资料") { act(QueueAction.Details); true },
                    CustomAccessibilityAction("从队列移除第 $number 首") { act(QueueAction.Remove); true }
                ) + actions.map { action -> CustomAccessibilityAction(action.label) { collect(action) } }
            }
            .songMenuInput(row.key) { if (active) menu.open() }
            .clickable(enabled = active, onClickLabel = "播放第 $number 首 ${song.title}") { act(QueueAction.Play) }
            .queueTapGuard()
            .padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!priorityEntry && !compact) {
            Cover(song, Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)))
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            if (priority != null) {
                Text(if (priority == 1) "下一首" else "插播 $priority",
                    style = MaterialTheme.typography.labelMedium, color = palette.primary)
            }
            SongTitle(song.title, if (current) palette.primary else palette.onSurface)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (song.vipBadge) Text("VIP", Modifier.padding(end = 4.dp),
                    style = MaterialTheme.typography.labelSmall, color = palette.primary)
                val style = MaterialTheme.typography.bodySmall
                if (credits.isNotEmpty() && onArtist != null) {
                    Text("$number ·", style = style, color = palette.onSurfaceVariant, maxLines = 1)
                    // Retire held keys and pending clicks when this occurrence moves between
                    // the full list, a search, the FIFO preview and a different queue.
                    key(context, row) {
                        PlayerArtistLinks(credits, { credit ->
                            if (active && !menu.retired && menu.token == null) onArtist(row, credit)
                        }, Modifier.weight(1f).queueCreditGuard(touch), enabled = active, style = style, album = song.album)
                    }
                } else {
                    val album = if (song.album.isBlank()) "" else " · ${song.album}"
                    Text("$number · ${song.artist.ifBlank { "未知歌手" }}$album", Modifier.weight(1f),
                        style = style, color = palette.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (priorityEntry) {
            IconButton(onClick = { act(QueueAction.Cancel) }, enabled = active, modifier = Modifier.size(PlayerTarget)) {
                Icon(Icons.Default.Close, "取消插播 ${song.title}，第 $number 首", Modifier.size(PlayerGlyph))
            }
        } else if (!compact && song.durationMs > 0) SongDuration(song.durationMs)
        Box(Modifier.size(PlayerTarget).rowMenuClick(active, menu::open), contentAlignment = Alignment.Center) {
            val color = LocalContentColor.current
            Icon(Icons.Default.MoreVert, "第 $number 首 ${song.title} 更多操作", Modifier.size(PlayerGlyph),
                tint = if (active) color else color.copy(alpha = .38f))
            if (active && token != null) key(menu, token) {
                ActionSheet("队列第 $number 首", menu::close, song) {
                    val popup = LocalView.current
                    MenuGrid(buildList {
                        add(MenuAction("播放第 $number 首", SettingsIcons.play) {
                            if (menu.take(token)) act(QueueAction.Play)
                        })
                        add(MenuAction(priorityLabel, if (change == QueueAction.Cancel) MenuIcons.remove else MenuIcons.next) {
                            if (menu.take(token)) act(change)
                        })
                        if (searchable) add(MenuAction(FIND_PLAYER_TITLE, MenuIcons.search) {
                            if (popup.hasWindowFocus() && menu.take(token)) findTitle()
                        })
                        if (shareable) add(MenuAction("分享歌曲信息", MenuIcons.share) {
                            if (popup.hasWindowFocus() && menu.take(token)) share()
                        })
                        add(MenuAction("歌曲资料", SettingsIcons.about) {
                            if (menu.take(token)) act(QueueAction.Details)
                        })
                        for (action in actions) {
                            val icon = when (action) {
                                QueueLibraryAction.LikeCloud -> MenuIcons.favorite
                                QueueLibraryAction.UnlikeCloud -> Icons.Default.Favorite
                                QueueLibraryAction.ReviewCloud, QueueLibraryAction.ReloadLocal -> ActionIcons.history
                                QueueLibraryAction.AddToPlaylist -> MenuIcons.addPlaylist
                                QueueLibraryAction.LikeLocal, QueueLibraryAction.UnlikeLocal -> MenuIcons.disc
                            }
                            add(MenuAction(action.label, icon) { if (menu.take(token)) collect(action) })
                        }
                    })
                    MenuCard {
                        MenuRow(MenuAction("从队列移除第 $number 首", MenuIcons.remove, destructive = true) {
                            if (menu.take(token)) act(QueueAction.Remove)
                        })
                    }
                }
            }
        }
    }
}
