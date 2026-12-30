package cn.flc.bk

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.flc.bk.player.playerArtists
import uniffi.bk_core.CollectionInfo
import java.util.Locale

/** A credit tap puts the artists first. Keep song tools available without making the
 * user scroll past them to choose a singer. A regular details visit opens them up front.
 */
@Composable
internal fun SongInformation(
    visit: BrowseModel.SongDetails, model: BrowseModel, dismiss: () -> Unit, find: (String) -> Unit,
    lookup: suspend (String) -> List<CollectionInfo> = model::findArtist, open: (Sheet) -> Unit
) {
    val song = visit.song
    val public = !song.isCloud && song.uri == null && song.id.startsWith("kg:")
    val credits = remember(song) { if (public) song.playerArtists() else emptyList() }
    val picking = visit.fromArtist && credits.isNotEmpty()
    val title = if (picking) "选择歌手" else "歌曲资料"
    val seconds = song.durationMs / 1000
    val duration = if (seconds > 0) String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60) else ""
    val subtitle = if (picking) listOf(song.album, duration).filter { it.isNotBlank() }
        .joinToString("  ·  ").ifBlank { song.artist } else song.artist
    ActionSheet(title, dismiss, song, songSubtitle = subtitle, headerLines = if (picking) 2 else Int.MAX_VALUE) {
        val session = LocalSheet.current
        var expanded by rememberSaveable { mutableStateOf(false) }
        @Composable fun artists() {
            if (credits.isNotEmpty()) ArtistPicker(visit, credits, { model.viewing(visit) }, lookup) {
                open(Sheet(Kind.ARTIST, it))
            }
        }
        if (picking) {
            artists()
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .clickable(!session.closed, role = Role.Button) {
                    if (!session.closed && model.viewing(visit)) expanded = !expanded
                }.heightIn(min = 48.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PageIcon(SettingsIcons.about, null)
                Text("歌曲资料", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                PageIcon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null)
            }
        }
        if (!picking || expanded) {
            val context = LocalContext.current
            fun leave(action: () -> Unit) {
                if (!model.viewing(visit)) return
                dismiss()
                action()
            }
            MenuGrid(buildList {
                if (song.canOpenCatalogue()) add(MenuAction("其他版本", MenuIcons.music) {
                    leave { model.songPanel.open(song, SongTab.VERSIONS) }
                })
                if (song.canFindTitle()) add(MenuAction("查找同名歌曲", MenuIcons.search) { find(song.title) })
                if (song.canReadComments()) add(MenuAction("查看评论", MenuIcons.comment) {
                    leave { model.showSongComments(song) }
                })
                if (song.shareText() != null) add(MenuAction("分享", MenuIcons.share) {
                    leave { context.shareSong(song, model) }
                })
            })
            MenuCard {
                val album = song.album.ifBlank { "查看专辑" }
                if (public && safeId(song.albumId)) {
                    MenuRow(MenuAction("专辑  ·  $album", MenuIcons.disc) {
                        open(Sheet(Kind.ALBUM, CollectionInfo(song.albumId, album, song.artwork)))
                    })
                } else if (song.album.isNotBlank()) Text("专辑  ·  $album", Modifier.padding(12.dp))
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val source = when {
                        song.isCloud -> "我的云盘"
                        song.uri != null -> "本地音乐"
                        else -> "在线曲库"
                    }
                    Text(listOf(source, duration, if (song.vipBadge) "VIP" else "").filter { it.isNotBlank() }
                        .joinToString("  ·  "), style = MaterialTheme.typography.bodyMedium)
                    if (public) {
                        val matched = LocalAudioCandidates.current?.contains(song)
                        Text(when {
                            matched == true -> "已找到本机匹配，播放前会核对文件和读取权限。"
                            song.localMatchHash() == null -> "未缓存音频。此版本无法核对本机文件，播放需要联网。"
                            matched == null -> "未缓存音频，本机匹配待核对。"
                            else -> "未缓存音频。播放需要联网，也可在“本地”中匹配已有文件。"
                        }, style = MaterialTheme.typography.bodySmall,
                            color = if (matched == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    QualityPanel(song)
                }
            }
        }
        if (!picking) artists()
    }
}

/** Show available album, chart or artist data without hiding a playable cached list. */
@Composable
internal fun CatalogHeading(page: CatalogPage, model: BrowseModel) {
    val value = page.sheet
    val info = page.info
    var showInfo by rememberSaveable(value.key) { mutableStateOf(false) }
    val title = info?.title?.takeIf { it.isNotBlank() } ?: value.item.title
    val cover = info?.cover?.takeIf { it.isNotBlank() } ?: value.item.cover
    Row(Modifier.padding(vertical = 16.dp).scrollReveal(), verticalAlignment = Alignment.CenterVertically) {
        if (value.followsToday && model.dailyFeed.accepts(value.item.id)) {
            val song = model.dailyFeed.data.tracks.firstOrNull { it.artwork.isNotBlank() }
            PrintedSleeve(Modifier.size(88.dp), 88.dp, song, daily = true, day = value.item.id)
        } else PageCover(value.item, Modifier.size(88.dp), themed = false, title = title, art = cover)
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(title, Modifier.songTopTitle().pageTitle(value.item), fontSize = 21.sp, lineHeight = 29.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (info != null) {
                val byline = listOfNotNull(
                    info.artist, info.publishDate, info.language, info.updateFrequency,
                    info.fans.takeIf { it >= 0 }?.let { "$it 人关注" }
                ).filter { it.isNotBlank() }.distinct().joinToString("  ·  ")
                if (byline.isNotBlank()) Text(byline, style = MaterialTheme.typography.bodySmall,
                    maxLines = 3, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (info.intro.isNotBlank()) {
                    if (value.kind == Kind.PLAYLIST) Text(info.intro, Modifier.padding(top = 5.dp),
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton({ showInfo = true }) { PageLinkLabel("查看简介") }
                }
            }
            if (page.fetching && info == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 10.dp))
            // A list refresh retries both calls. Display a shared outage only once.
            page.infoError?.takeUnless { page.artistSection == ArtistSection.HOT && model.detail.error == it }?.let { error ->
                TextButton(model::describe) { Text("资料加载失败，重试", maxLines = 2) }
                if (info == null) Subtitle(error)
            }
        }
    }
    if (info != null && info.artists.isNotEmpty() && value.kind == Kind.ALBUM) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            info.artists.forEach { card ->
                AssistChip(
                    onClick = { model.open(Sheet(Kind.ARTIST, card), linked = true) },
                    label = { Text(card.title) },
                    trailingIcon = { PageIcon(ActionIcons.open, null) }
                )
            }
        }
    }
    if (showInfo && info != null) PaneAlertDialog(
        onDismissRequest = { showInfo = false },
        title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = { Text(info.intro, Modifier.verticalScroll(rememberScrollState()), lineHeight = 24.sp) },
        confirmButton = { TextButton({ showInfo = false }) { Text("关闭") } }
    )
    if (value.kind == Kind.ARTIST) {
        ArtistFollow(model, value.item)
        ArtistTabs(page.artistSection) { model.selectArtistSection(page, it) }
    }
}
