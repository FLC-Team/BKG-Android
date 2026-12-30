package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.Track

/** Version actions keep the same menu and player as the source list. Selecting a tab or
 * reading comments must never enqueue a recording, including after the source changes.
 */
@Composable
internal fun SongDetailsDialog(
    model: BrowseModel, likes: List<Track>, current: String?, find: (String) -> Unit
) {
    val session = model.songPanel.session?.takeIf { it.visible } ?: return
    val parent = remember(session) { model.catalogPage }
    val favorites = remember(likes) { likes.mapTo(hashSetOf()) { it.recordingId } }
    DiscussionSheet(session::back, wide = true) {
        val rows = session.versions.result.items
        val indices = remember(rows) { rows.indices.associateBy { rows[it].recordingId } }
        val hearts = if (session.tab == SongTab.VERSIONS && rows.isNotEmpty()) rememberSongFavorites(model) else null
        CompositionLocalProvider(LocalCatalogFavorites provides hearts) {
            SongDetailsContent(session, find) { version ->
                val index = indices[version.recordingId] ?: return@SongDetailsContent
                CatalogSongRow(version, model, version.recordingId in favorites, find,
                    index, rows.size, current?.let(indices::get) ?: -1, version = session) { kind ->
                    if (model.catalogPage !== parent) return@CatalogSongRow
                    // The verified version belongs to the dialog, not the playlist below it.
                    // Keep that playlist on Back even when it does not contain this recording.
                    val links = version.catalogLinks()
                    val card = if (kind == Kind.ARTIST) links?.artist else links?.album
                    if (parent == null || card == null) model.openSongLink(version, kind)
                    else model.open(Sheet(kind, card), linked = true)
                }
            }
        }
    }
}

private val songTabs = SongTab.entries.map { it.label }

/** Retain positions while switching tabs, including the filter strip and an open reply.
 * Render only the selected body so outgoing controls cannot receive input during motion.
 */
@Composable
internal fun SongDetailsContent(
    session: SongPanel.Session, find: (String) -> Unit, versionRow: @Composable (Track) -> Unit
) = key(session) {
    val source = session.source
    val comments = session.discussion
    val versions = session.versions
    val reading = session.tab == SongTab.COMMENTS
    val shown = comments.feed
    val replies = reading && shown.thread != null
    val records = rememberLazyListState()
    val categories = rememberLazyListState()
    val words = rememberLazyListState()
    BoxWithConstraints(Modifier.fillMaxSize().semantics { paneTitle = "歌曲详情" }) {
        val compact = maxHeight < 300.dp || maxWidth < 310.dp
        val narrow = maxWidth < 300.dp * LocalDensity.current.fontScale
        Column(Modifier.fillMaxSize().padding(top = if (compact) 2.dp else 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = if (replies) 4.dp else 18.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (replies) IconButton({
                    if (session.tab == SongTab.COMMENTS && comments.feed === shown) session.back()
                }) {
                    PageIcon(Icons.AutoMirrored.Filled.ArrowBack, "返回评论")
                }
                if (!compact && !narrow && !replies) {
                    Cover(source, Modifier.size(54.dp), themed = true)
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    if (!compact) Text(if (replies) "评论回复" else "BEHIND THE MUSIC",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(source.title.publicMediaLabel() ?: "歌曲详情", Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!compact) source.artist.publicMediaLabel()?.let { Subtitle(it) }
                }
                if (!reading) IconButton({ versions.load() }, enabled = !versions.loading) {
                    PageIcon(Icons.Default.Refresh, "刷新版本")
                }
                IconButton(session::dismiss) { PageIcon(Icons.Default.Close, "关闭歌曲详情") }
            }
            Box(Modifier.padding(horizontal = 16.dp).padding(top = if (compact) 0.dp else 10.dp)) {
                Tabs(songTabs, session.tab.ordinal) { session.select(SongTab.entries[it]) }
            }
            HorizontalDivider()
            // The refresh action lives above the scrolled list. Keep its outcome visible
            // without discarding rows or moving the reader to the bottom of the page.
            if (!reading && versions.showRefreshStatus) {
                if (versions.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(versions.error.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(versions::retry) { Text("重试") }
                }
            }
            DestinationPage(session.tab.ordinal, Modifier.fillMaxWidth().weight(1f), session.visible) {
                if (reading) CommentFeedList(comments, categories, words, showSummary = true)
                else VersionRows(source, versions, records, find, versionRow)
            }
        }
    }
}

@Composable
private fun VersionRows(
    source: Track, versions: SongVersions, position: LazyListState,
    find: (String) -> Unit, row: @Composable (Track) -> Unit
) {
    val page = versions.result
    LazyColumn(Modifier.fillMaxSize(), position, contentPadding = PaddingValues(18.dp, 8.dp)) {
        item("find") {
            Column {
                Text("酷狗提供的翻唱、现场版及其他关联录音，歌名可能不同。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (source.canFindTitle()) TextButton({ find(source.title) }) { Text("查找同名歌曲") }
                CatalogColumnHeader(page.items.size)
            }
        }
        items(page.items, key = { it.recordingId }) { row(it) }
        if (!versions.showRefreshStatus) item("status:" + page.page) {
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                val problem = versions.error
                when {
                    versions.loading && page.items.isEmpty() -> LoadingRows("正在加载其他版本")
                    versions.loading -> LinearProgressIndicator()
                    problem != null -> {
                        Text(problem, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(versions::retry) { Text("重试") }
                    }
                    page.more -> TextButton({ versions.load(append = true) }) { Text("更多版本") }
                    page.items.isEmpty() -> Text("暂时没有其他版本")
                    else -> Subtitle("已显示 ${page.items.size} 个版本")
                }
            }
        }
    }
}
