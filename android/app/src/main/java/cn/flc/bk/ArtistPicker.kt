package cn.flc.bk

import android.icu.text.BreakIterator
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import cn.flc.bk.player.Track
import cn.flc.bk.player.playerButtonKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import uniffi.bk_core.CollectionInfo

// The sheet's raised cards are lighter than the background in dark mode.
private val ColorScheme.artistHint get() = lerp(onSurfaceVariant, onSurface, .4f)

/** A response arriving while the activity is stopped must not navigate or load another page. */
internal suspend fun Lifecycle.deliverArtists(
    matches: List<CollectionInfo>, selected: () -> Boolean, accept: (List<CollectionInfo>) -> Unit
) = withResumed {
    if (selected()) accept(matches)
}

/** Name-only credits search in place. Only a confirmed destination consumes the sheet.
 * The visit survives rotation, but a closing sheet and superseded attempts lose ownership immediately.
 */
@Composable
internal fun ArtistPicker(
    visit: BrowseModel.SongDetails, credits: List<SongArtist>, current: () -> Boolean,
    lookup: suspend (String) -> List<CollectionInfo>, open: (CollectionInfo) -> Unit
) {
    val session = LocalSheet.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val names = remember(credits) { credits.groupingBy { it.name }.eachCount() }
    var reload by remember(visit) { mutableIntStateOf(0) }
    val name = visit.artistName
    val attempt = reload
    var matches by remember(visit, name, attempt) { mutableStateOf<List<CollectionInfo>?>(null) }
    var error by remember(visit, name, attempt) { mutableStateOf<String?>(null) }
    fun selected() = !session.closed && current() && visit.artistName == name && reload == attempt
    fun navigate(artist: CollectionInfo) {
        if (selected() && session.take()) open(artist)
    }
    LaunchedEffect(visit, name, attempt, lifecycle) {
        if (name.isBlank() || !lifecycle.withResumed { selected() }) return@LaunchedEffect
        try {
            val result = lookup(name)
            ensureActive()
            lifecycle.deliverArtists(result, ::selected) { rows ->
                when (rows.size) {
                    0 -> error = "没有找到同名歌手，可在搜索中查看其他结果"
                    1 -> navigate(rows.single())
                    else -> matches = rows
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            if (selected()) error = (e as? IllegalStateException)?.message ?: "暂时无法加载歌手"
        }
    }
    val choices = matches
    val fullName = visit.song.artist.takeIf {
        visit.song.artists.isEmpty() && credits.size > 1 && it.length <= 256 && it.publicMediaLabel() != null
    }
    val rows = if (fullName == null) credits else credits + SongArtist(fullName)
    MenuSection(when {
        rows.size == 1 && choices != null -> "选择同名歌手"
        visit.fromArtist -> "选择歌手"
        else -> "歌手"
    })
    MenuCard {
        rows.forEachIndexed { index, artist ->
            val full = index == credits.size
            val searching = artist.id.isEmpty() && name == artist.name
            val sameName = !full && names.getValue(artist.name) > 1
            if (index > 0) ArtistDivider()
            if (searching && choices != null) {
                if (rows.size > 1) Text("选择同名歌手", Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    .semantics { heading(); liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.artistHint)
                choices.forEachIndexed { i, candidate ->
                    key(candidate.id) {
                        if (i > 0) ArtistDivider()
                        ArtistRow(candidate.title, i, id = candidate.id, cover = candidate.cover) {
                            navigate(candidate)
                        }
                    }
                }
            } else {
                ArtistRow(if (full) "按完整署名查找" else artist.name, index,
                    id = artist.id.takeIf { sameName }, search = artist.id.isEmpty(), full = full,
                    busy = searching && error == null, error = error.takeIf { searching }) {
                    if (selected()) {
                        if (artist.id.isNotEmpty()) navigate(CollectionInfo(artist.id, artist.name, ""))
                        else {
                            visit.artistName = artist.name
                            reload++
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistDivider() {
    HorizontalDivider(Modifier.padding(start = 68.dp, end = 14.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(.07f))
}

/** Keep the disambiguating ID on its own line, including under large type and long band names. */
@Composable
private fun ArtistRow(
    label: String, index: Int, id: String? = null, cover: String = "", search: Boolean = false,
    full: Boolean = false, busy: Boolean = false, error: String? = null, click: () -> Unit
) {
    val c = MaterialTheme.colorScheme
    val view = LocalView.current
    val enabled = !busy && !LocalSheet.current.closed
    val activate = { if (enabled && view.hasWindowFocus()) click() }
    val action = when {
        error != null -> "重试"
        search -> "查找歌手"
        else -> "查看歌手"
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).playerButtonKeys(enabled, activate)
        .clickable(enabled = enabled, role = Role.Button, onClickLabel = action, onClick = activate)
        .heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (full) Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            PageIcon(MenuIcons.artist, null, tint = c.onSurfaceVariant)
        } else ArtistPortrait(label, index, id, cover)
        Column(Modifier.weight(1f)) {
            Text(label, style = if (full) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
                fontWeight = if (full) FontWeight.Normal else FontWeight.Medium)
            val detail = when {
                busy -> "正在查找…"
                error != null -> error
                id != null -> "ID $id"
                else -> null
            }
            if (detail != null) Text(detail, Modifier.semantics { if (search) liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall, color = c.artistHint)
        }
        when {
            busy -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            error != null -> PageIcon(Icons.Default.Refresh, "重试", tint = c.onSurface)
            search -> PageIcon(MenuIcons.search, null, tint = c.onSurfaceVariant)
            else -> PageIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
        }
    }
}

/** Credits have no portrait URL. Use the first complete grapheme unless an exact match
 * supplies a portrait through the same artwork pipeline as the catalogue.
 */
@Composable
private fun ArtistPortrait(label: String, index: Int, id: String?, cover: String) {
    val c = MaterialTheme.colorScheme
    val tint = when (index % 4) {
        0 -> c.primary
        1 -> Color(0xff428f84)
        2 -> Color(0xff9561b8)
        else -> Color(0xffc47754)
    }
    val base = c.surfaceContainer.copy(alpha = 1f)
    val gradient = Brush.linearGradient(listOf(lerp(base, tint, .10f), lerp(base, tint, .32f)))
    val initial = remember(label) {
        val iterator = BreakIterator.getCharacterInstance()
        iterator.setText(label)
        label.take(iterator.next().coerceAtLeast(0)).uppercase()
    }
    Box(Modifier.size(44.dp).clip(CircleShape).background(gradient).clearAndSetSemantics {},
        contentAlignment = Alignment.Center) {
        val initialSize = with(LocalDensity.current) { 24.dp.toSp().value.coerceAtMost(18f).sp }
        Text(initial, fontSize = initialSize, lineHeight = initialSize * 1.2f, maxLines = 1,
            fontWeight = FontWeight.Medium, color = lerp(c.onSurface, tint, .35f))
        if (id != null && cover.isNotBlank()) CoverImage(Track(id, label, artwork = cover), false, null, null)
    }
}
