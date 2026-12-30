package cn.flc.bk

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.LifecycleStartEffect
import cn.flc.bk.player.Track
import uniffi.bk_core.CollectionInfo

private val sections = listOf(Kind.RANK, Kind.PLAYLIST, Kind.SONG, Kind.ALBUM)
private val sectionsEn = listOf("ON THE CHARTS", "PLAYLISTS", "NEW MUSIC", "NEW ALBUMS")

/** Use the available pane width after navigation rails, split detail or pinned queue. */
internal fun discoveryColumns(kind: Kind, width: Int, fontScale: Float): Int {
    val scale = fontScale.coerceIn(1f, 1.5f)
    return when (kind) {
        Kind.PLAYLIST, Kind.ALBUM -> (width / (156 * scale)).toInt().coerceIn(if (width < 294) 1 else 2, 6)
        Kind.SONG -> (width / (366 * scale)).toInt().coerceIn(1, 3)
        else -> (width / (315 * scale)).toInt().coerceIn(1, 3)
    }
}

@Composable
internal fun Discover(model: BrowseModel, likes: List<Track>, find: (String) -> Unit, showing: Boolean) {
    val browse = model.discovery
    val page = browse.current
    val option = sections.indexOf(page.kind)
    val region = if (page.kind == Kind.ALBUM) AlbumRegion.entries.first { it.code == page.tag } else null
    val results = page.data
    val current = currentCatalogRow(results.tracks)
    LifecycleStartEffect(page, showing) {
        browse.chartVisibility(showing && page === browse.charts)
        browse.pageVisibility(page.takeIf { showing })
        if (showing && page !== browse.charts && page.data.page == 0 && page.data.error == null) page.load()
        onStopOrDispose {
            browse.chartVisibility(false)
            browse.pageVisibility(null)
        }
    }
    val style = LocalDesktopStyle.current
    val favorites = remember(likes) { likes.mapTo(hashSetOf()) { it.recordingId } }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        val columns = discoveryColumns(page.kind, maxWidth.value.toInt(), androidx.compose.ui.platform.LocalDensity.current.fontScale)
        // A theme may enlarge both the page title and the tab strip. Keep the same usable grid
        // height by scrolling the header with the content on short windows.
        val extraHeader = style.space("sm", 10) + style.space("md", 17) + style.space("sm", 9) - 36.dp
        val short = maxHeight < 390.dp + extraHeader.coerceAtLeast(0.dp)
        val header: @Composable () -> Unit = {
            PageTitle(sectionsEn[option], "发现") {
                IconButton({ find("") }) { PageIcon(Icons.Default.Search, "搜索") }
                IconButton(browse::refresh, enabled = !results.loading) { PageIcon(Icons.Default.Refresh, "刷新") }
            }
            Tabs(listOf("榜单", "歌单", "新歌", "新碟"), option) { browse.select(sections[it]) }
            if (page.kind == Kind.PLAYLIST) PlaylistTags(browse)
            if (region != null) AlbumRegions(region, maxWidth) { browse.select(Kind.ALBUM, it.code) }
        }
        Column {
            if (!short) Column(Modifier.padding(top = 12.dp)) { header() }
            key(page) {
                val shortLayout by rememberUpdatedState(short)
                val grid = remember {
                    val first = if (short && !page.headerVisible) page.index + 1 else page.index
                    LazyGridState(first, if (!short && page.headerVisible) 0 else page.offset)
                }
                DisposableEffect(grid) {
                    onDispose {
                        if (grid.layoutInfo.totalItemsCount > 0) {
                            val first = grid.firstVisibleItemIndex
                            page.index = (first - if (shortLayout) 1 else 0).coerceAtLeast(0)
                            page.offset = grid.firstVisibleItemScrollOffset
                            page.headerVisible = first == 0 && (shortLayout || page.offset == 0)
                        }
                    }
                }
                CatalogSongFrame(model, results, enabled = page.kind == Kind.SONG,
                    isCurrent = { browse.current === page && page.data.tracks === results.tracks }) { actions ->
                    LazyVerticalGrid(GridCells.Fixed(columns), state = grid,
                        horizontalArrangement = Arrangement.spacedBy(style.space("md", 14)),
                        contentPadding = PaddingValues(top = style.space("sm", 8), bottom = 26.dp)) {
                        if (short) item("header", span = { GridItemSpan(maxLineSpan) }) { Column { header() } }
                        if (actions != null) item("song-actions", span = { GridItemSpan(maxLineSpan) }) {
                            CatalogSongToolbar(actions)
                        }
                        items(results.cards, key = { "card:" + it.id }) { card ->
                            val open = { model.open(Sheet(page.kind, card)) }
                            if (page.kind == Kind.RANK) CardRow(card, open = open)
                            else Sleeve(card, open)
                        }
                        itemsIndexed(results.tracks, key = { index, song -> "track:$index:" + song.id }) { index, song ->
                            CatalogSongRow(song, model, song.recordingId in favorites, find, index, results.count,
                                current, actions = actions)
                        }
                        // The loading placeholder used to reappear as the last grid item, so Compose
                        // restored the first visible key at the bottom of a newly loaded category.
                        item("feedback:" + results.page, span = { GridItemSpan(maxLineSpan) }) {
                            Feedback(results, region?.let { "${it.label}暂无新碟" } ?: "这里还没有内容",
                                page::moreOrRetry)
                        }
                    }
                }
            }
        }
    }
}

/** Keep the active region reachable after returning from album details or narrowing a pane.
 * Horizontal scrolling leaves every tab a full touch target even with enlarged system text.
 */
@Composable
private fun AlbumRegions(selected: AlbumRegion, width: Dp, choose: (AlbumRegion) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val position = rememberLazyListState(selected.ordinal)
    LaunchedEffect(selected, width) {
        val layout = position.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.index == selected.ordinal }
        if (item == null || item.offset < layout.viewportStartOffset || item.offset + item.size > layout.viewportEndOffset) {
            position.scrollToItem(selected.ordinal)
        }
    }
    LazyRow(Modifier.fillMaxWidth().selectableGroup(), state = position,
        horizontalArrangement = Arrangement.spacedBy(LocalDesktopStyle.current.space("xs", 4))) {
        items(AlbumRegion.entries, key = { it.code }) { region ->
            val active = region == selected
            Box(Modifier.clip(RoundedCornerShape(14.dp))
                .then(if (active) Modifier.background(colors.primaryContainer) else Modifier)
                .selectable(active, role = Role.Tab, onClick = { choose(region) })
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center) {
                Text(region.label, color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun Sleeve(item: CollectionInfo, open: () -> Unit) {
    val style = LocalDesktopStyle.current
    Column(Modifier.padding(bottom = style.space("md", 14)).clip(RoundedCornerShape(15.dp)).clickable(onClick = open)) {
        Cover(Track(item.id, item.title, artwork = item.cover), Modifier.fillMaxWidth().aspectRatio(1f), themed = true)
        Text(item.title, Modifier.padding(style.space("xs", 3), style.space("sm", 9)), fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
            lineHeight = 22.sp, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PlaylistTags(browse: Discovery) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val tags = browse.tags
    val current = browse.current.tag
    val colors = MaterialTheme.colorScheme
    val position = rememberLazyListState()
    LaunchedEffect(current, tags) {
        val index = tags.indexOfFirst { it.id == current }
        if (index >= 0 && position.layoutInfo.visibleItemsInfo.none { it.index == index }) {
            position.scrollToItem(index)
        }
    }
    val entry: @Composable (CollectionInfo) -> Unit = { tag ->
        val active = tag.id == current
        Box(Modifier.clip(RoundedCornerShape(14.dp))
            .selectable(active, role = Role.Tab, onClick = {
                expanded = false
                browse.select(Kind.PLAYLIST, tag.id)
            }).heightIn(min = 48.dp).padding(10.dp, 6.dp), contentAlignment = Alignment.Center) {
            Text(tag.title, color = if (active) colors.primary else colors.onSurfaceVariant,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                maxLines = 2, fontSize = 14.sp, overflow = TextOverflow.Ellipsis)
        }
    }
    if (tags.size > 1) Row(verticalAlignment = Alignment.CenterVertically) {
        LazyRow(Modifier.weight(1f), state = position) { items(tags, key = { it.id }) { entry(it) } }
        IconButton({ expanded = true }) { PageIcon(Icons.Default.KeyboardArrowDown, "全部歌单分类") }
    }
    if (browse.tagError) TextButton(browse::loadTags) { Text("分类加载失败，点击重试") }
    if (expanded) PaneAlertDialog({ expanded = false }, title = { Text("歌单分类") }, text = {
        LazyVerticalGrid(GridCells.Adaptive(90.dp), Modifier.heightIn(max = 440.dp)) {
            items(tags, key = { it.id }) { entry(it) }
        }
    }, confirmButton = { TextButton({ expanded = false }) { Text("关闭") } })
}
