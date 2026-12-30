package cn.flc.bk

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import uniffi.bk_core.CollectionInfo
import java.util.Locale

/** A response arriving while the activity is stopped must not navigate or load another page. */
internal suspend fun Lifecycle.deliverArtists(
    matches: List<CollectionInfo>, selected: () -> Boolean, accept: (List<CollectionInfo>) -> Unit
) = withResumed {
    if (selected()) accept(matches)
}

/** Only a deliberate artist selection can start a public name lookup. Private tracks stay local. */
@Composable
internal fun SongInformation(
    visit: BrowseModel.SongDetails, model: BrowseModel, dismiss: () -> Unit, find: (String) -> Unit, open: (Sheet) -> Unit
) {
    val song = visit.song
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val public = !song.isCloud && song.uri == null && song.id.startsWith("kg:")
    val context = LocalContext.current
    val credits = remember(song) { if (public) song.performers() else emptyList() }
    val names = remember(credits) { credits.groupingBy { it.name }.eachCount() }
    var name by visit::artistName
    var reload by remember(song.id) { mutableIntStateOf(0) }
    var choices by remember(song.id) { mutableStateOf<List<CollectionInfo>>(emptyList()) }
    var message by remember(song.id) { mutableStateOf<String?>(null) }
    var busy by remember(song.id) { mutableStateOf(false) }
    val selectedName = name
    val attempt = reload
    LaunchedEffect(visit, selectedName, attempt, lifecycle) {
        fun selected() = model.viewing(visit) && name == selectedName && reload == attempt
        if (!selected()) return@LaunchedEffect
        choices = emptyList()
        message = null
        busy = name.isNotBlank() && public
        if (!busy) return@LaunchedEffect
        try {
            if (!lifecycle.withResumed { selected() }) return@LaunchedEffect
            val response = model.findArtist(selectedName)
            ensureActive()
            lifecycle.deliverArtists(response, ::selected) { matches ->
                when (matches.size) {
                    0 -> message = "没有找到同名歌手，可在搜索中查看其他结果"
                    1 -> open(Sheet(Kind.ARTIST, matches.single()))
                    else -> choices = matches
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            if (!selected()) return@LaunchedEffect
            message = (e as? IllegalStateException)?.message ?: "暂时无法加载歌手"
        } finally {
            if (selected()) busy = false
        }
    }
    PaneAlertDialog(
        onDismissRequest = dismiss,
        title = { Text("歌曲资料") },
        text = {
            LazyColumn(Modifier.heightIn(max = 500.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Cover(song, Modifier.size(68.dp))
                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                            Text(song.title, fontSize = 18.sp, fontWeight = FontWeight.Medium, lineHeight = 26.sp)
                            if (song.artist.isNotBlank()) Text(song.artist, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    val source = when {
                        song.isCloud -> "我的云盘"
                        song.uri != null -> "本地音乐"
                        else -> "在线曲库"
                    }
                    val length = song.durationMs / 1000
                    val duration = if (length > 0) String.format(Locale.ROOT, "  ·  %d:%02d", length / 60, length % 60) else ""
                    Subtitle(source + duration + if (song.vipBadge) "  ·  VIP" else "")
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
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        if (song.canOpenCatalogue()) TextButton({
                            dismiss()
                            model.songPanel.open(song, SongTab.VERSIONS)
                        }) { Text("其他版本") }
                        if (song.canFindTitle()) TextButton({ find(song.title) }) { Text("查找同名歌曲") }
                        if (song.canReadComments()) TextButton({
                            dismiss()
                            model.showSongComments(song)
                        }) { Text("查看评论") }
                        if (song.shareText() != null) {
                            TextButton({ context.shareSong(song, model) }) { Text("分享") }
                        }
                    }
                    QualityPanel(song)
                    val album = song.album.ifBlank { "查看专辑" }
                    if (public && safeId(song.albumId)) {
                        TextButton({ open(Sheet(Kind.ALBUM, CollectionInfo(song.albumId, album, song.artwork))) }) {
                            PageLinkLabel("专辑  ·  $album")
                        }
                    } else if (song.album.isNotBlank()) Text("专辑  ·  $album", Modifier.padding(top = 8.dp))
                    if (credits.isNotEmpty()) {
                        Text("歌手", Modifier.padding(top = 12.dp), fontWeight = FontWeight.Medium)
                        if (song.artists.isEmpty() && credits.size > 1) TextButton({ name = song.artist; reload++ }) {
                            PageLinkLabel("按完整署名查找")
                        }
                        credits.forEach { artist ->
                            val label = if (artist.id.isNotEmpty() && names.getValue(artist.name) > 1)
                                "${artist.name}  ·  ID ${artist.id}" else artist.name
                            TextButton({
                                if (artist.id.isNotEmpty()) {
                                    name = ""
                                    open(Sheet(Kind.ARTIST, CollectionInfo(artist.id, artist.name, "")))
                                } else {
                                    name = artist.name
                                    reload++
                                }
                            }, enabled = !busy || name != artist.name) {
                                PageLinkLabel(label)
                            }
                        }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        message?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (choices.size > 1) Text("选择同名歌手", Modifier.padding(vertical = 10.dp))
                    }
                }
                items(choices, key = { it.id }) { artist ->
                    CardRow(artist.copy(title = "${artist.title}  ·  ID ${artist.id}")) {
                        open(Sheet(Kind.ARTIST, artist))
                    }
                }
            }
        },
        confirmButton = { TextButton(dismiss) { Text("关闭") } }
    )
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
