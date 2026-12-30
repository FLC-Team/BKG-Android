package cn.flc.bk

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

internal enum class ArtistSection(val label: String) {
    HOT("热门歌曲"), SINGLES("最新单曲"), ALBUMS("专辑")
}

/** Release order is an in-memory window. Only popular songs own the ARTIST shelf. */
internal class ArtistSingles {
    var data by mutableStateOf(Results())
        private set
    var revision by mutableIntStateOf(0)
        private set
    var index = 0
    var offset = 0
    val initial get() = data.page == 0 && !data.loading && data.error == null
    val nextAppend get() = if (data.error != null) retryAppend else data.more
    // Keep the spinner and retry beside the control that triggered a refresh of a long list.
    val headerFeedback get() = data.count > 0 && (if (data.loading) !loadingAppend else data.error != null && !retryAppend)
    private var loadingAppend = false
    private var retryAppend = false
    private var task: Job? = null
    private var saved: Results? = null
    private var interrupted: ReconnectReads.Interrupted? = null

    /** A backed-up artist may have missed a reconnect. Only its visible pane can resume it. */
    fun needsRetry(visible: ArtistSingles?, reads: ReconnectReads) =
        visible === this && !data.loading && data.error != null && reads.ready(interrupted)

    /** Two headings precede the songs and one feedback row follows them. Ignore a layout
     * from before the last append or refresh, including a page with overlapping recordings.
     */
    fun tailPage(expectedRevision: Int, items: Int, lastVisible: Int): Int? {
        val rows = data
        if (revision != expectedRevision || rows.page == 0 || !rows.more || rows.loading ||
            rows.error != null || rows.count == 0 || items != rows.count + 3) return null
        return rows.page.takeIf { lastVisible in rows.count until items }
    }

    fun cancel() {
        task?.cancel()
        task = null
        saved?.let { data = it }
        saved = null
    }

    /** Retry the failed page, including page one after a failed refresh. A cancelled request
     * cannot publish into a reopened artist, even if the native call finishes after cancel.
     */
    fun load(
        scope: CoroutineScope, append: Boolean, visible: () -> Boolean, reads: ReconnectReads? = null,
        read: suspend (Int) -> Results
    ) {
        val previous = data
        if (!scope.isActive || !visible() || previous.loading || append && !previous.more) return
        val base = if (append) previous.copy(error = null) else Results()
        val pending = previous.copy(loading = true, error = null)
        loadingAppend = append
        data = pending
        saved = previous
        task = scope.launch {
            var failure: ReconnectReads.Interrupted? = null
            try {
                check(base.page < 10_000) { "已达到分页上限，请刷新" }
                val page = base.page + 1
                val batch = if (reads == null) read(page) else {
                    reads.read(VisibleRead.SINGLES, { failure = it }) { read(page) }
                }
                ensureActive()
                if (!visible()) return@launch
                check(batch.received == batch.tracks.size && batch.cards.isEmpty() &&
                    batch.received <= DISCOVERY_PAGE_SIZE && batch.tracks.all {
                        it.catalogueRequest() != null
                    }) { "单曲列表不完整，请重试" }
                val next = base.plusPage(batch, browse = true, requested = DISCOVERY_PAGE_SIZE)
                check(next.count <= next.total) { "单曲总数已变化，请刷新" }
                interrupted = null
                data = next
                if (!append && previous.page > 0) {
                    index = 0
                    offset = 0
                    revision++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (!visible()) return@launch
                retryAppend = append
                interrupted = failure
                data = previous.copy(error = (e as? IllegalStateException)?.message ?: "最新单曲读取失败")
            } finally {
                if (data === pending) data = previous
                if (isActive) saved = null
            }
        }
    }
}

@Composable
internal fun ArtistTabs(section: ArtistSection, choose: (ArtistSection) -> Unit) {
    Tabs(ArtistSection.entries.map { it.label }, section.ordinal) { choose(ArtistSection.entries[it]) }
}

/** Watch just the final two songs and footer. Layout passes, focus changes and movement
 * within that region cannot request the same page twice. Explicit retry stays independent.
 */
@Composable
internal fun ArtistSinglesPaging(
    singles: ArtistSingles, revision: Int, position: LazyListState, visible: () -> Boolean, append: () -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    val exposed by rememberUpdatedState(visible)
    val more by rememberUpdatedState(append)
    LaunchedEffect(singles, revision, position, lifecycle, window) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            fun candidate(): Int? {
                if (!window.isWindowFocused || !exposed()) return null
                val layout = position.layoutInfo
                if (layout.viewportSize.height <= 0) return null
                return singles.tailPage(revision, layout.totalItemsCount,
                    layout.visibleItemsInfo.lastOrNull()?.index ?: -1)
            }
            snapshotFlow { candidate() }.filterNotNull().distinctUntilChanged().collect { page ->
                if (lifecycle.currentState == Lifecycle.State.RESUMED && candidate() == page) more()
            }
        }
    }
}

/** Save the viewport with this page in the detail trail, independently of the popular list. */
@Composable
internal fun ArtistSinglesList(
    singles: ArtistSingles, model: BrowseModel, likes: List<Track>, find: (String) -> Unit,
    header: @Composable () -> Unit, moreOrRetry: () -> Unit
) {
    val data = singles.data
    val parent = model.catalogPage?.takeIf { it.singles === singles }
    val headerFeedback = singles.headerFeedback
    val revision = singles.revision
    val position = key(singles, revision) { rememberLazyListState(singles.index, singles.offset) }
    ArtistSinglesPaging(singles, revision, position, visible = {
        model.visibleSingles === singles && parent != null && model.catalogPage === parent && parent.showSingles
    }, append = moreOrRetry)
    // A hit on the old footer must not append again (or refresh) after automatic completion.
    val manual = { if (singles.revision == revision && singles.data === data) moreOrRetry() }
    DisposableEffect(singles, position) {
        onDispose {
            if (singles.revision == revision && position.layoutInfo.totalItemsCount > 0) {
                singles.index = position.firstVisibleItemIndex
                singles.offset = position.firstVisibleItemScrollOffset
            }
        }
    }
    val liked = remember(likes) { likes.mapTo(hashSetOf()) { it.recordingId } }
    val current = currentCatalogRow(data.tracks)
    val navigation = remember(position, data.tracks, current) {
        SongListNavigation(current, data.tracks.getOrNull(current)?.id)
    }
    CatalogSongFrame(model, data, enabled = true, position = position, firstSong = 2,
        barTitle = "最新单曲", headerFocus = navigation.header, isCurrent = {
            parent?.showSingles == true && model.catalogPage === parent &&
                singles.revision == revision && singles.data === data
        }) { actions ->
        SongTable(position, data.count, navigation) { numberWidth, duration, credits ->
            item {
                Column(Modifier.songJumpAnchor(navigation.header).focusable()) {
                    header()
                    if (headerFeedback) Feedback(data, "暂时没有单曲", manual)
                }
            }
            item {
                if (actions != null) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Subtitle(if (data.estimated) "已显示 ${data.count} 首" else "已显示 ${data.count} / ${data.total} 首")
                        }
                        if (!actions.selecting) TextButton(actions::playLoaded) { Text("播放已加载") }
                    }
                }
            }
            itemsIndexed(data.tracks, key = { _, song -> song.id }) { index, song ->
                if (actions != null) SongRow(song, model, song.recordingId in liked, find, active = index == current,
                    number = index + 1, numberWidth = numberWidth, showDuration = duration, showCredits = credits,
                    modifier = if (index == current) Modifier.songJumpAnchor(navigation.current) else Modifier,
                    slot = index, swipeCurrent = actions::canOpenLink, selected = actions.selected(index),
                    selecting = actions.selecting,
                    select = if (actions.selectable(index)) ({ actions.toggle(index) }) else null,
                    onLink = if (actions.selecting) null else { kind ->
                        if (parent != null && actions.canOpenLink()) model.openSongLink(song, kind, parent)
                    }) { actions.click(index) }
            }
            if (!headerFeedback) item { Feedback(data, "暂时没有单曲", manual) }
        }
    }
}
