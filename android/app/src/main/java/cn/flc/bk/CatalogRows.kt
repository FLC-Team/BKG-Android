package cn.flc.bk

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import uniffi.bk_core.CollectionInfo

/** Only the confirmed recording matters here. Position ticks must not rescan a long list. */
@Composable
internal fun currentCatalogRow(tracks: List<Track>, playback: StateFlow<PlaybackState> = Playback.state): Int {
    if (tracks.isEmpty()) return -1
    val live = playback.collectAsStateWithLifecycle()
    val current = remember(live) { derivedStateOf(referentialEqualityPolicy()) { live.value.current } }
    val index by remember(tracks, current) { derivedStateOf { tracks.currentOccurrence(current.value) } }
    return index
}

internal data class CatalogLinks(
    val artistLabel: String?, val artist: CollectionInfo?, val albumLabel: String?, val album: CollectionInfo?
)

/** A missing artist ID or a collaboration must go through the existing credit chooser.
 * Titles, playlist entry IDs and user IDs are never treated as catalogue IDs.
 */
internal fun Track.catalogLinks(): CatalogLinks? {
    if (catalogueRequest() == null) return null
    val credits = performers()
    val artistLabel = if (credits.isNotEmpty() && credits.all { it.name.publicMediaLabel() != null }) {
        credits.joinToString("、") { it.name }.publicMediaLabel()
    } else null
    val single = credits.singleOrNull()?.takeIf { artistLabel != null && safeId(it.id) }
    val albumLabel = album.publicMediaLabel()
    val albumCard = if (safeId(albumId)) CollectionInfo(albumId, albumLabel ?: "查看专辑", artwork) else null
    if (artistLabel == null && albumCard == null) return null
    return CatalogLinks(artistLabel, single?.let { CollectionInfo(it.id, it.name, "") },
        albumCard?.title ?: albumLabel, albumCard)
}

internal val LocalCatalogFavorites = compositionLocalOf<SongFavorites?> { null }

/** A table reserves space for two 48 dp actions and a fixed duration before distributing
 * the remaining width over the three text fields. The compact byline has its own threshold.
 */
internal data class CatalogColumns(val number: Dp, val duration: Dp, val byline: Boolean)

internal fun catalogColumns(width: Dp, count: Int, fontScale: Float, gap: Dp): CatalogColumns {
    val scale = fontScale.coerceAtLeast(1f)
    val gutter = (count.toString().length.coerceAtLeast(2) * 8f * scale + 8f).dp
    val number = if (width >= 170.dp + 74.dp * scale + gutter) gutter else 0.dp
    val byline = width >= 245.dp + 105.dp * scale + gutter
    val duration = (20.dp + 56.dp * scale).coerceAtMost(104.dp)
    val minimum = gutter + 52.dp + 96.dp + duration + 356.dp * scale + gap * 2
    return CatalogColumns(number, if (width >= minimum) duration else 0.dp, byline)
}

/** Use the same fixed slots and weighted cells as the row. The labels are visual aids,
 * separate from screen-reader actions and the identically named search tabs.
 */
@Composable
internal fun CatalogColumnHeader(count: Int) {
    val gap = LocalDesktopStyle.current.space("sm", 11)
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val slots = catalogColumns(maxWidth, count, scale, gap)
        if (slots.duration == 0.dp || count == 0) return@BoxWithConstraints
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).clearAndSetSemantics { },
            verticalAlignment = Alignment.CenterVertically) {
            @Composable fun label(name: String, modifier: Modifier, align: TextAlign = TextAlign.Start) {
                Text(name, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                    lineHeight = 18.sp, textAlign = align, maxLines = 1)
            }
            label("#", Modifier.width(slots.number).padding(end = 8.dp), TextAlign.End)
            Spacer(Modifier.width(52.dp))
            label("歌曲", Modifier.weight(1f).padding(start = gap))
            label("歌手", Modifier.weight(.6f))
            label("专辑", Modifier.weight(.7f))
            label("时长", Modifier.width(slots.duration), TextAlign.Center)
            Spacer(Modifier.width(96.dp))
        }
    }
}

/** Measure the actual grid cell or search pane, not the window containing a second pane.
 * The other-versions dialog keeps its original compact row until the whole table fits.
 */
@Composable
internal fun CatalogSongRow(
    song: Track, model: BrowseModel, liked: Boolean, find: (String) -> Unit,
    index: Int, count: Int, current: Int, actions: CatalogSongActions? = null,
    version: SongPanel.Session? = null,
    onLink: (Kind) -> Unit = { model.openSongLink(song, it) }
) {
    val scale = LocalDensity.current.fontScale
    val gap = LocalDesktopStyle.current.space("sm", 11)
    val favorites = LocalCatalogFavorites.current
    val selecting = actions?.selecting == true
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val slots = catalogColumns(maxWidth, count, scale, gap)
        val table = slots.duration > 0.dp
        val compactVersion = version != null && !table
        val scope = key(song, table, slots.byline, version) { rememberCoroutineScope() }
        fun visible() = scope.isActive && (actions == null || actions.canOpenLink()) &&
            (version == null || version.visible && version.tab == SongTab.VERSIONS &&
                version.versions.result.items.getOrNull(index) === song)
        SongRow(song, model, liked, find, active = current == index, number = if (compactVersion) 0 else index + 1,
            slot = index, swipeCurrent = ::visible,
            selected = actions?.selected(index) == true, selecting = selecting, inVersions = version != null,
            select = if (actions != null && actions.selectable(index)) ({ actions.toggle(index) }) else null,
            numberWidth = slots.number, showDuration = !compactVersion && slots.byline, columnDuration = slots.duration,
            inlineFavorite = if (table && favorites != null && !selecting) {
                { SongFavorite(song, favorites, false, ::visible) }
            } else null,
            onLink = if (selecting || compactVersion) null else { kind ->
                if (visible()) {
                    version?.dismiss()
                    onLink(kind)
                }
            }) {
            if (actions != null) actions.click(index) else if (visible()) {
                version?.dismiss()
                model.play(song)
            }
        }
    }
}

/** Preserve alignment for absent metadata, and never manufacture a link from an unverified ID. */
@Composable
internal fun RowScope.CatalogCredits(song: Track, links: CatalogLinks?, onLink: ((Kind) -> Unit)?) {
    @Composable fun cell(label: String, weight: Float, kind: Kind, linked: Boolean) {
        val area = Modifier.weight(weight).padding(end = 8.dp)
        if (linked && onLink != null) {
            CreditLink(label, area, if (kind == Kind.ARTIST) "查看歌手" else "查看专辑") { onLink(kind) }
        } else {
            Text(label, area, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    cell(links?.artistLabel ?: song.artist.publicMediaLabel() ?: "未知歌手", .6f, Kind.ARTIST, links?.artistLabel != null)
    cell(links?.albumLabel ?: song.album.publicMediaLabel() ?: "—", .7f, Kind.ALBUM, links?.album != null)
}

@Composable
internal fun CatalogByline(links: CatalogLinks, onLink: (Kind) -> Unit, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        links.artistLabel?.let { label ->
            CreditLink(label, Modifier.weight(1f, fill = false), "查看歌手") { onLink(Kind.ARTIST) }
            if (links.albumLabel != null) Subtitle("  ·  ")
        }
        links.albumLabel?.let { label ->
            if (links.album != null) {
                CreditLink(label, Modifier.weight(1f, fill = false), "查看专辑") { onLink(Kind.ALBUM) }
            } else Box(Modifier.weight(1f)) { Subtitle(label) }
        }
    }
}

@Composable
private fun CreditLink(label: String, modifier: Modifier, action: String, open: () -> Unit) {
    Box(modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).songCreditGuard()
        .clickable(role = Role.Button, onClickLabel = action, onClick = open),
        contentAlignment = Alignment.CenterStart) {
        Text(label, color = MaterialTheme.colorScheme.primary, fontSize = 12.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
    }
}
