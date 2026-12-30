package cn.flc.bk

import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.flc.bk.player.Track
import uniffi.bk_core.CollectionInfo

/** Keep a six-track preview evenly divisible on a phone. Use the visible pane's width. */
internal fun homeColumns(width: Float, scale: Float): Int {
    val available = width / scale.coerceAtLeast(1f)
    return when {
        available >= 920f -> 6
        available >= 355f -> 3
        else -> 2
    }
}

private fun Modifier.reveal(scope: LazyItemScope, motion: Boolean) = with(scope) {
    if (motion) this@reveal.animateItem(fadeInSpec = tween(190), placementSpec = tween(210), fadeOutSpec = null)
    else this@reveal
}

internal enum class HomePickAction { PLAY, SEARCH, ARTIST }

/** Curated results are public catalogue rows. Never submit a provider's local label or cloud metadata. */
internal fun Track.pickSearchWord(): String? = if (uri == null && canFindTitle()) searchWord(title) else null

/** A replacement batch may have exactly the same songs. Retire its predecessor's callbacks
 * while retaining actions on the visible batch after an unsuccessful refresh.
 */
internal fun Results.acceptsPick(displayed: List<Track>, song: Track): Boolean =
    tracks === displayed && !song.unavailable && displayed.any { it === song }

/** The curated shelf has separate targets for the cover, title and credit. The recent and
 * local shelf remains a single play target, with no route to an external search.
 */
@Composable
internal fun HomeSongRow(
    songs: List<Track>, columns: Int, gap: Dp, controls: Boolean,
    select: (Track, HomePickAction) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().scrollReveal(), horizontalArrangement = Arrangement.spacedBy(gap)) {
        songs.forEach { song ->
            key(song.id) {
                Column(Modifier.weight(1f)) {
                    val searchable = remember(controls, song) { controls && song.pickSearchWord() != null }
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .coverClick(onClickLabel = "播放歌曲") { select(song, HomePickAction.PLAY) }
                        .then(if (controls) Modifier.semantics { contentDescription = "播放 ${song.title}" } else Modifier)) {
                        Box {
                            Cover(song, Modifier.fillMaxWidth().aspectRatio(1f), themed = true)
                            if (controls) {
                                PageIcon(ActionIcons.play, null,
                                    Modifier.align(Alignment.BottomEnd).padding(7.dp)
                                        .background(colors.surface, CircleShape).padding(5.dp),
                                    tint = colors.onSurface)
                            }
                            val badge = when {
                                LocalAudioCandidates.current?.contains(song) == true -> "本机"
                                song.vipBadge -> "VIP"
                                else -> null
                            }
                            if (badge != null) Text(badge, Modifier.align(Alignment.TopStart).padding(6.dp)
                                .background(colors.surface, RoundedCornerShape(6.dp)).padding(5.dp, 2.dp),
                                fontWeight = FontWeight.Medium, color = colors.onSurface, fontSize = 11.sp)
                        }
                        if (!controls) {
                            Text(song.title, Modifier.padding(top = LocalDesktopStyle.current.space("xs", 6)),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontSize = 14.sp, lineHeight = 20.sp)
                            Subtitle(song.artist.ifEmpty { if (song.uri == null) "未知歌手" else "本地音乐" })
                        }
                    }
                    if (controls) {
                        val title = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
                        Box(if (searchable) title.clickable(role = Role.Button, onClickLabel = "搜索同名歌曲") {
                            select(song, HomePickAction.SEARCH)
                        } else title, contentAlignment = Alignment.CenterStart) {
                            Text(song.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                fontSize = 14.sp, lineHeight = 20.sp)
                        }
                        val credit = song.artist.ifBlank { song.performers().joinToString("、") { it.name } }
                        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button, onClickLabel = "查看歌手或歌曲资料") {
                                select(song, HomePickAction.ARTIST)
                            },
                            contentAlignment = Alignment.CenterStart) {
                            Text(credit.ifBlank { "歌曲资料" }, color = colors.onSurfaceVariant,
                                fontSize = 12.sp, lineHeight = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        repeat(columns - songs.size) { Spacer(Modifier.weight(1f)) }
    }
}

@Composable
private fun PickPlaceholders(columns: Int, gap: Dp) {
    Row(Modifier.fillMaxWidth().semantics { contentDescription = "正在加载精选歌曲" },
        horizontalArrangement = Arrangement.spacedBy(gap)) {
        val color = MaterialTheme.colorScheme.onSurface.copy(alpha = .075f)
        repeat(columns) {
            Column(Modifier.weight(1f)) {
                Spacer(Modifier.fillMaxWidth().aspectRatio(1f).background(color, RoundedCornerShape(12.dp)))
                Spacer(Modifier.padding(top = 8.dp).fillMaxWidth(.7f).height(16.dp).background(color, CircleShape))
            }
        }
    }
}

internal fun LazyListScope.homePicks(
    result: Results, seeded: Boolean, verified: Boolean, syncing: Boolean,
    columns: Int, gap: Dp, motion: Boolean, expanded: Boolean,
    expand: () -> Unit, refresh: () -> Unit, start: () -> Unit, select: (Track, HomePickAction) -> Unit
) {
    val more = result.count > 6
    val songs = if (expanded) result.tracks else result.tracks.take(6)
    item("picks:header") {
        Section("MADE FOR YOU", "为你精选",
            if (seeded && result.count > 0 && !result.loading) "换一批" else null, action = refresh)
        if (result.count > 0 && result.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (result.count > 0 && result.error != null) {
            Text(result.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
    songs.chunked(columns).forEachIndexed { index, row ->
        item("picks:row:$index") {
            Box(Modifier.reveal(this, motion)) { HomeSongRow(row, columns, gap, true, select) }
        }
    }
    item("picks:end") {
        when {
            !seeded && syncing || seeded && result.count == 0 && result.error == null && result.page == 0 ->
                PickPlaceholders(columns, gap)
            !seeded || result.count == 0 -> Surface(
                Modifier.fillMaxWidth().scrollReveal(), shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(when {
                        !verified -> "同步“我喜欢”后，在这里发现更多音乐"
                        !seeded -> "从喜欢的曲库歌曲开始"
                        else -> result.error ?: "暂时没有精选歌曲"
                    }, style = MaterialTheme.typography.bodyMedium)
                    TextButton(if (seeded) refresh else start) {
                        Text(when {
                            !verified -> "查看我喜欢"
                            !seeded -> "先听每日推荐"
                            else -> "重新加载"
                        })
                    }
                }
            }
            more -> ExpandSection(expanded, "查看全部 ${result.count} 首", "收起精选", expand)
            else -> Spacer(Modifier.height(2.dp))
        }
    }
}

@Composable
private fun ExpandSection(expanded: Boolean, open: String, close: String, toggle: () -> Unit) {
    TextButton(toggle, Modifier.fillMaxWidth().semantics {
        stateDescription = if (expanded) "已展开" else "已收起"
    }) { Text(if (expanded) close else open) }
}

/** Expansion only changes the visible window of the shared chart directory. It must never
 * refetch the directory, reset discovery's scroll or switch the user's discovery category.
 */
internal fun LazyListScope.homeCharts(
    data: Results, columns: Int, gap: Dp, motion: Boolean, expanded: Boolean,
    toggle: () -> Unit, showCharts: () -> Unit, reload: () -> Unit, open: (CollectionInfo) -> Unit
) {
    item("charts:heading") {
        Section("ON THE CHARTS", "此刻流行",
            if (data.count > 4 && !expanded) "全部榜单" else null, action = showCharts)
    }
    val cards = if (expanded) data.cards else data.cards.take(4)
    cards.chunked(columns).forEachIndexed { index, row ->
        item("charts:row:$index") {
            Row(Modifier.reveal(this, motion).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                row.forEach { chart ->
                    key(chart.id) {
                        Box(Modifier.weight(1f)) { CardRow(chart) { open(chart) } }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
    item("charts:end") {
        if (data.count > 4) ExpandSection(expanded, "展开 ${data.count} 个榜单", "收起榜单", toggle)
        if (data.error != null || data.loading || data.count == 0) {
            val fresh = data.page == 0 && data.error == null
            Feedback(if (fresh) data.copy(loading = true) else data, "暂时没有可用榜单", reload)
            if (!fresh && !data.loading && data.count == 0 && data.error == null) {
                TextButton(reload) { Text("重新加载榜单") }
            }
        }
    }
}
