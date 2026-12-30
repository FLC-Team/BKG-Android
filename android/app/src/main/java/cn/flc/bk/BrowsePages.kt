package cn.flc.bk

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.*
import kotlinx.coroutines.*
import uniffi.bk_core.CollectionInfo

private fun LazyListScope.page(data: Results, type: Kind, model: BrowseModel, likes: List<Track>,
                               find: (String) -> Unit, retry: () -> Unit) {
    items(data.cards) { card -> CardRow(card) { model.open(Sheet(type, card)) } }
    items(data.tracks) { song -> SongRow(song, model, likes.any { it.id == song.id }, find) }
    item { Feedback(data, "这里还没有内容", retry) }
}

/** Each search tab retains a separate list position, page and request. */
@Composable
internal fun SearchPage(model: BrowseModel, likes: List<Track>, find: (String) -> Unit, back: () -> Unit,
               positions: List<SearchPosition>) {
    val search = model.searchUi
    LifecycleStartEffect(search) {
        search.attach()
        onStopOrDispose { search.detach() }
    }
    SearchPanel(model, back, positions) {
        val type = search.kind
        val result = search.result
        val current = currentCatalogRow(result.tracks)
        val liked = remember(likes) { likes.map { it.recordingId }.toSet() }
        key(type, search.submitted) {
            val position = positions[searchKinds.indexOf(type)]
            search.scrollRequest?.let { request ->
                LaunchedEffect(request, position) {
                    position.reset()
                    search.consumedScroll(type, request)
                }
            }
            if (type == Kind.SONG || type == Kind.LYRICS) {
                CatalogSongFrame(model, result, enabled = true, position = position.list, isCurrent = {
                    search.showingResults && search.kind == type && search.result.tracks === result.tracks
                }) { actions ->
                    RevealColumn(state = position.list, contentPadding = PaddingValues(bottom = 24.dp)) {
                        if (result.count > 0) item {
                            SearchHeading(result)
                            if (actions != null) CatalogSongToolbar(actions)
                            CatalogColumnHeader(result.tracks.size)
                        }
                        itemsIndexed(result.tracks) { index, song ->
                            Column {
                                CatalogSongRow(song, model, song.recordingId in liked, find,
                                    index, result.count, current, actions = actions)
                                if (type == Kind.LYRICS) SearchMatch(
                                    result.searchCaptions.getOrNull(index).orEmpty(), search.submitted)
                            }
                        }
                        item { Feedback(result, "没有找到匹配的" + type.label + "，换个关键词试试", search::load) }
                    }
                }
            } else SearchCards(type, result, position, search::load) { model.open(Sheet(type, it)) }
        }
    }
}

@Composable
private fun Suggestion(word: String, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = action).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(word, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        PageIcon(ActionIcons.open, null, tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
fun DetailPage(model: BrowseModel, value: Sheet, likes: List<Track>, find: (String) -> Unit, back: () -> Unit) {
    val page = model.catalogPage?.takeIf { it.sheet == value } ?: return
    val data = model.detail
    val refresh: () -> Unit = { if (model.catalogPage === page) model.open(value) }
    var showPeriods by remember { mutableStateOf(false) }
    val header: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) { PageIcon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
            Text(value.kind.label, Modifier.widthIn(max = 100.dp).songTopTitle()
                .dailyTitle(value.item.id.takeIf { value.followsToday }),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically) {
                if (value.kind == Kind.RANK) TextButton({
                    showPeriods = true
                    if (model.periods.page == 0) model.loadPeriods()
                }) { Text("历史期次") }
                if (value.kind == Kind.DAILY || value.kind == Kind.ARCHIVE) {
                    if (!value.followsToday && model.signedIn) {
                        TextButton(model::openToday) { Text("回到今天") }
                    }
                    TextButton(model::browseDays) { Text("往期日推") }
                }
                PlaylistActions(model, value)
                if (canReadDiscussion(value.kind, value.item.id)) {
                    TextButton({ if (model.sheet == value) model.discussion.open(value.kind, value.item) }) {
                        Text("评论")
                    }
                }
            }
            if (value.archived) Text("离线记录")
            else if (page.showSingles) IconButton({ model.loadArtistSingles(page) },
                enabled = !page.singles.data.loading) { PageIcon(Icons.Default.Refresh, "刷新最新单曲") }
            else IconButton(refresh, enabled = !data.loading) { PageIcon(Icons.Default.Refresh, "刷新") }
        }
        if (value.kind == Kind.LISTEN) {
            val choices = ListeningPeriod.entries
            Tabs(choices.map { it.title }, choices.indexOfFirst { it.id == value.item.id }) { index ->
                model.selectListeningPeriod(page, choices[index])
            }
        } else CatalogHeading(page, model)
        if (value.kind == Kind.PLAYLIST) SimilarPlaylists(page, model)
        if (page.artistSection == ArtistSection.HOT) {
            if (!value.archived) SnapshotNotice(page.snapshot, data) { model.retrySnapshot(page, data) }
            if (data.loading && data.count > 0) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (data.error != null && (data.count > 0 || data.fromSnapshot)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        if (data.fromSnapshot) Text(if (data.count == 0) "本机已保存空歌单" else "正在浏览本机快照 · ${data.count} 首")
                        else if (data.more) Text("仅显示已加载的 ${data.count} 首")
                        Text(data.error, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(refresh) { Text("刷新列表") }
                }
            }
        }
    }
    if (page.showSingles) {
        ArtistSinglesList(page.singles, model, likes, find, header) {
            model.loadArtistSingles(page, append = page.singles.nextAppend)
        }
    } else if (page.showAlbums) {
        val albums = page.albums
        val pos = rememberLazyListState(page.albumIndex, page.albumOffset)
        val scope = rememberCoroutineScope()
        DisposableEffect(page, pos) {
            onDispose {
                page.albumIndex = pos.firstVisibleItemIndex
                page.albumOffset = pos.firstVisibleItemScrollOffset
            }
        }
        RevealColumn(Modifier.fillMaxSize(), pos, contentPadding = PaddingValues(20.dp, 12.dp)) {
            item {
                header()
                Tabs(listOf("最新发行", "最热专辑"), if (page.hot) 1 else 0) { choice ->
                    if (page.hot != (choice == 1)) {
                        model.loadArtistAlbums(hot = choice == 1)
                        scope.launch { pos.scrollToItem(0) }
                    }
                }
            }
            items(albums.cards, key = { "album:${it.id}" }) { card ->
                CardRow(card) { model.open(Sheet(Kind.ALBUM, card), linked = true) }
            }
            item { Feedback(albums, "暂时没有专辑") { model.loadArtistAlbums(append = page.nextAppend) } }
        }
    } else {
        val pos = key(page, page.filterRevision) { rememberLazyListState() }
        SongList(model, data.tracks, likes, find, value.key, pos, header) {
            if (data.count == 0 && !(data.error != null && data.fromSnapshot)) {
                val empty = when {
                    data.emptyPlaylistId != null -> "歌单暂无歌曲"
                    value.archived -> "本机已无这一天的记录"
                    value.followsToday -> "今日暂无推荐"
                    else -> "还没有歌曲"
                }
                Feedback(data, empty, refresh)
            }
        }
    }
    if (showPeriods) PaneAlertDialog({ showPeriods = false }, title = { Text("选择期次") }, text = {
        LazyColumn(Modifier.heightIn(max = 450.dp)) {
            item { Suggestion("最新一期") { model.open(value.copy(period = "")); showPeriods = false } }
            items(model.periods.cards) { edition ->
                Suggestion(edition.title) { model.open(value.copy(period = edition.id)); showPeriods = false }
            }
            item { Feedback(model.periods, "暂无历史期次", model::loadPeriods) }
        }
    }, confirmButton = { TextButton({ showPeriods = false }) { Text("返回") } })
}

internal class LibraryPanel(val position: LazyListState, val input: SongListInput)

/** Keep the nine bounded page states above the tab switch. Only the currently visible list
 * attaches to its adapter. Multi-selection remains transient and is cleared by showLibraryPage.
 */
@Composable
internal fun rememberLibraryPanels(selection: MutableState<Set<String>>) = List(9) { page ->
    key(page) {
        val position = rememberLazyListState()
        val input = rememberSongListInput(page, selection = selection)
        remember(position, input) { LibraryPanel(position, input) }
    }
}

@Composable
internal fun LibraryPage(model: BrowseModel, pos: LazyListState, liked: LibraryRead<List<Track>>, find: (String) -> Unit,
                pick: () -> Unit, scan: () -> Unit, input: SongListInput, favorites: LibraryPanel,
                showTitle: Boolean = true, favoritesOnly: Boolean = false) {
    val page = model.libraryPage
    val scope = rememberCoroutineScope()
    // Attaching an empty adapter before Room emits would clamp a restored position to the header.
    val likes = liked.value.orEmpty()
    val tracks = when (page) {
        0 -> model.library.collectAsStateWithLifecycle().value
        1 -> liked
        2 -> model.recent.collectAsStateWithLifecycle().value
        else -> null
    }
    val directory = if (page == 3) model.offlineLists.collectAsStateWithLifecycle().value else null
    // Keep the page above the loading return. Room can resubscribe after the Activity stops.
    val matchingPage = rememberSaveable(model, page) { mutableIntStateOf(0) }
    val read = tracks ?: directory
    if (read?.loading == true) return
    val saved = directory?.value.orEmpty()
    val hearts = if (page == 3 && model.signedIn) model.accountMusic?.hearts.orEmpty() else emptyList()
    val hasOffline = saved.isNotEmpty() || hearts.isNotEmpty()
    val onlyLocal = page == 3 && input.matchedOnly.value
    val offline = if (directory?.value != null) rememberOfflineResult(model, saved, input.filter.value, hearts)
        .visible(onlyLocal) else null
    val index = LocalAudioCandidates.current
    val canBrowse = offline != null && index != null && directory?.issue == null && offline.hasMatchedSongs()
    // Keep the dialog outside the lazy header. A resize can dispose that item while the dialog is open.
    if (matchingPage.intValue > 0 && page == 3 && offline != null && !offline.loading && !offline.counting) {
        if (canBrowse) {
            val query = input.filter.value.trim()
            val source = remember(model, input, saved, OfflineFavoriteKey(hearts), index, offline, query, onlyLocal) {
                model.offlineSongSource(input, query, onlyLocal, saved, hearts, index, offline)
            }
            OfflineSongsDialog(source, query, matchingPage) { matchingPage.intValue = 0 }
        } else LaunchedEffect(Unit) {
            matchingPage.intValue = 0
            model.notify("匹配或列表已变化，请重新选择")
        }
    }
    // During a pending scan keep the real saved position detached from the empty adapter.
    val listPosition = if (offline?.loading == true) rememberLazyListState() else pos
    val shelf = listOf("local", "${model.owner}:liked", "${model.owner}:recent", "sheets", "mine", "following", "${model.owner}:hearts",
        "${model.owner}:history", "${model.owner}:releases")[page]
    LaunchedEffect(page) {
        if (!model.signedIn) return@LaunchedEffect
        when (page) {
            5 -> if (model.followed.page == 0 && model.followed.error == null) model.loadFollowed()
            7 -> if (!model.remotePlays.loaded && model.remotePlays.error == null) model.remotePlays.load()
            8 -> if (!model.newReleases.loaded && model.newReleases.error == null) model.newReleases.load()
        }
    }
    val songs = when (page) {
        0, 1, 2 -> tracks?.value.orEmpty()
        6 -> model.accountMusic?.hearts.orEmpty()
        else -> emptyList()
    }
    // Both the visible rows and the full-list check use this page's one document picker.
    val recovery = if (page == 0) rememberAudioRecovery(model) else null
    var checking by remember(model, page) { mutableStateOf(false) }
    if (recovery != null && checking) LocalFileCheckDialog(model, songs, recovery) { checking = false }
    val libraryHeader: @Composable () -> Unit = {
        if (showTitle) PageTitle("MY COLLECTION", "我的音乐") {
            IconButton({ find("") }) { PageSearchIcon() }
        }
        val labels = listOf("本地", "本机喜欢", "最近播放", "离线歌单", "账号歌单", "关注歌手", "我喜欢", "云端最近", "关注新作")
        val pages = if (model.signedIn) listOf(6, 4, 0, 1, 2, 7, 3, 5, 8) else listOf(0, 1, 2, 3)
        val top = LocalSongTop.current
        if (!favoritesOnly) Tabs(pages.map { labels[it] }, pages.indexOf(page)) {
            val issue = read?.issue
            when {
                page != pages[it] -> model.showLibraryPage(pages[it])
                issue != null -> issue.retry()
                top != null -> top()
                else -> scope.launch { pos.scrollToItem(0) }
            }
        }
        read?.issue?.let { LibraryReadNotice(it) }
    }
    if (read != null && read.value == null) {
        // An unavailable database is not an empty shelf. Keep navigation and retry usable,
        // without binding the real list position or exposing destructive tools on missing rows.
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp, 12.dp)) {
            item { libraryHeader() }
        }
        return
    }
    if (page == 7 && model.signedIn) {
        RemoteHistoryList(model, model.remotePlays, pos, likes, find, header = libraryHeader)
        return
    }
    SongList(model, songs, likes, find, shelf, listPosition, {
        libraryHeader()
        if (page == 6) FavoriteHeader(model, showHeading = !favoritesOnly)
        if (page == 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(pick, enabled = !model.scanning) { Text("选择文件") }
                OutlinedButton(scan, enabled = !model.scanning) { Text("扫描音乐") }
            }
            LocalFileTools(model, songs.isNotEmpty()) { checking = true }
            LocalIndexButton(model.localAudio, songs.size, model.scanning)
            if (model.scanning) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
        }
        if (page == 4 && model.signedIn) {
            AccountHeader(model)
            Suggestion("我的云盘") { model.open(Sheet(Kind.CLOUD, CollectionInfo("files", "我的云盘", ""))) }
            for (period in ListeningPeriod.entries) {
                Suggestion("听歌排行 · ${period.title}") { period.open(model) }
            }
        }
        if (page == 5 && model.signedIn) {
            Section("FOLLOWING", "关注歌手", "刷新", action = model::loadFollowed)
            VerifyFollow(model)
        }
        if (page == 8 && model.signedIn) {
            Section("NEW RELEASES", "关注歌手新作", "刷新") { model.newReleases.load() }
        }
        if (offline != null && hasOffline) {
            OfflineSearch(input, offline, model.signedIn,
                showSongs = if (canBrowse) ({ matchingPage.intValue = 1 }) else null)
            if (index != null && offline.problem == null && !canBrowse && !offline.loading &&
                !offline.counting && !onlyLocal && input.filter.value.isBlank()) {
                TextButton({ model.showLibraryPage(0) }) { Text("前往本地匹配已有文件") }
            }
        }
    }, source = input, recovery = recovery, extraRows = {
        offline?.favorite?.let { favorite ->
            item(key = "${model.owner}:hearts") {
                FavoriteOfflineCard(favorite) {
                    if (model.owner == Catalog.owner && model.accountMusic?.hearts === hearts) {
                        favorites.input.changeFilter(favorite.filter)
                        favorites.input.matchedOnly.value = onlyLocal
                        favorites.position.requestScrollToItem(0)
                        model.showLibraryPage(6)
                    }
                }
            }
        }
        if (offline != null) items(offline.hits, key = { it.link.key }) { hit ->
            OfflineCard(hit) {
                // A directory search, including a title-only match, overrides the prior visit.
                val explicit = onlyLocal || input.filter.value.isNotBlank()
                hit.link.open(model, hit.filter.takeIf { explicit }, onlyLocal)
            }
        }
        if (model.signedIn) when (page) {
            4 -> accountDirectory(model)
            5 -> page(model.followed, Kind.ARTIST, model, likes, find, model::loadFollowed)
            8 -> {
                items(model.newReleases.rows) { card -> CardRow(card) { model.open(Sheet(Kind.ALBUM, card)) } }
                item { PersonalFooter(model.newReleases, "近期没有新作") }
            }
        }
    }) {
        if (page < 4 && songs.isEmpty() && (page != 3 || !hasOffline)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Cover(Track("empty", ""), Modifier.size(110.dp).clip(CircleShape))
                Text(listOf("把你的音乐带进来", "还没有喜欢的歌曲", "暂无收听记录", "还没有保存的列表")[page],
                    Modifier.padding(top = 22.dp, bottom = 4.dp), fontWeight = FontWeight.Medium, fontSize = 19.sp)
                Text(listOf("选择音频文件，或授权扫描系统媒体库。", "在歌曲菜单中选择加入本机喜欢。", "收听满 30 秒或短曲的一半后记入。", "打开完整榜单或歌单后，可以离线浏览。")[page],
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            }
        }
    }
}
