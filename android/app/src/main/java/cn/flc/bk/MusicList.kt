package cn.flc.bk

import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.semantics.selected as songSelected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.*
import cn.flc.bk.lyrics.LyricTarget
import coil.compose.AsyncImage
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.bk_core.AccountPlaylist
import uniffi.bk_core.CollectionInfo

/** Artwork is itself the visual target. Preserve activation semantics without a white flash. */
internal fun Modifier.coverClick(
    enabled: Boolean = true, onClickLabel: String? = null, onClick: () -> Unit
) = clickable(interactionSource = null, indication = null, enabled = enabled,
    role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)

@Composable
fun Cover(
    song: Track, modifier: Modifier, themed: Boolean = false,
    previous: Painter? = null, onPainter: ((Painter?) -> Unit)? = null
) {
    CoverSurface(modifier) { CoverImage(song, themed, previous, onPainter) }
}

@Composable
internal fun BoxScope.CoverImage(
    song: Track, themed: Boolean, previous: Painter?, onPainter: ((Painter?) -> Unit)?
) {
    val picture = playerCoverData(song)
    val data = picture.bytes
    if (data != null) {
        val image = Modifier.matchParentSize()
        val fade = remember(data) { themed && previous == null }
        AsyncImage(data, null, if (fade) image.themeArtwork(data) else image,
            placeholder = previous, onSuccess = { onPainter?.invoke(it.painter) },
            onError = { onPainter?.invoke(null) }, contentScale = ContentScale.Crop)
    } else if (picture.loading) {
        if (previous != null) Image(previous, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
    } else if (onPainter != null) SideEffect { onPainter(null) }
}

@Composable
internal fun CoverSurface(modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(modifier.clip(RoundedCornerShape(14)).background(c.primary.copy(.13f)), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2
            drawCircle(Color(0xff232532), r * .78f)
            repeat(8) { i ->
                drawCircle(Color.White.copy(.1f), r * (.4f + .04f * i), style = androidx.compose.ui.graphics.drawscope.Stroke(r / 100))
            }
            drawCircle(c.primary, r * .32f)
            drawCircle(Color.White, r * .062f)
        }
        content()
    }
}

@Composable
fun Subtitle(value: String) {
    Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
        maxLines = 1, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
}

@Composable
fun CardRow(card: CollectionInfo, subtitle: String? = null, open: () -> Unit) {
    val style = LocalDesktopStyle.current
    Row(Modifier.padding(bottom = style.space("sm", 8)).fillMaxWidth().scrollReveal().clip(RoundedCornerShape(16.dp))
        .background(MaterialTheme.colorScheme.surface).coverClick(onClick = open).padding(style.space("sm", 10)),
        verticalAlignment = Alignment.CenterVertically) {
        CompositionLocalProvider(LocalPageSurface provides MaterialTheme.colorScheme.surface) {
            PageCover(card, Modifier.size(52.dp))
            Column(Modifier.weight(1f).padding(horizontal = style.space("sm", 13))) {
                Text(card.title, Modifier.pageTitle(card), fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        PageIcon(ActionIcons.open, null, Modifier.padding(end = 8.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
fun Feedback(data: Results, empty: String, retry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        when {
            data.loading && data.count == 0 -> LoadingRows("正在加载列表")
            data.loading -> LinearProgressIndicator()
            data.error != null -> {
                Text(data.error, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(retry) { Text("重试") }
            }
            data.count == 0 -> Text(empty, color = MaterialTheme.colorScheme.onSurfaceVariant)
            data.more -> TextButton(retry) { Text("加载更多") }
        }
    }
}

/** Share display metadata only. Never derive an external link from a credential or a media URI. */
internal fun Context.shareSong(song: Track, model: BrowseModel) {
    val message = song.shareText() ?: return model.notify("此曲目没有可分享的信息")
    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message)
    try {
        startActivity(Intent.createChooser(share, "分享歌曲信息"))
    } catch (_: ActivityNotFoundException) {
        model.notify("未找到可用的分享应用")
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SongRow(song: Track, model: BrowseModel, liked: Boolean, find: (String) -> Unit,
            selected: Boolean = false, select: (() -> Unit)? = null,
            allowRemove: Boolean = false, active: Boolean = false,
            playlist: AccountPlaylist? = null, inVersions: Boolean = false,
            recover: ((Track) -> Unit)? = null, failedLocalPlay: Boolean = false,
            number: Int = 0, numberWidth: Dp = 0.dp, showDuration: Boolean = false,
            modifier: Modifier = Modifier, onLink: ((Kind) -> Unit)? = null,
            showCredits: Boolean = showDuration, selecting: Boolean = selected,
            inlineFavorite: (@Composable () -> Unit)? = null,
            columnDuration: Dp = 0.dp, slot: Int = -1, swipeCurrent: () -> Boolean = { false },
            play: () -> Unit = { model.play(song) }) {
    val style = LocalDesktopStyle.current
    val table = columnDuration > 0.dp
    if (song.unavailable) {
        Row(modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
            SongNumber(number, numberWidth, false)
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                PageIcon(Icons.Default.Lock, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(song.title, Modifier.padding(start = style.space("sm", 11)), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val context = LocalContext.current
    var menu by remember(model, song) { mutableStateOf<Any?>(null) }
    val cloudLike = model.usesAccount(song)
    val favorite = model.isFavorite(song, liked)
    // Compact rows use plain text. Resolve the full catalogue credits only for the open menu.
    val needLinks = table || onLink != null && (showCredits || menu != null)
    val links = remember(song, needLinks) { if (needLinks) song.catalogLinks() else null }
    val missing = recover != null && song.uri != null && missingLocalAudio(song.uri, failedLocalPlay)
    val c = MaterialTheme.colorScheme
    val gestures = LocalSongGestures.current
    val checked = if (gestures != null && slot in gestures.slots.indices)
        gestures.range?.checked(slot) ?: selected else selected
    SwipeSongRow(modifier, song, model, !missing && select != null && slot >= 0,
        swipeCurrent, { menu = Any() }, Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .background(if (checked) c.primary.copy(.1f) else Color.Transparent)
        .songMenuInput(song.id) { menu = Any() }
        .songSelectionTarget(select)
        .semantics { if (select != null) songSelected = selected }
        .combinedClickable(onClick = { if (missing) recover?.invoke(song) else play() },
            onClickLabel = when {
                missing -> "重新选择文件"
                select == null -> null
                !selecting -> "播放歌曲"
                selected -> "取消选中"
                else -> "选中"
            },
            onLongClickLabel = if (select == null) "更多操作" else if (selected) "取消选中" else "多选",
            onLongClick = select ?: { menu = Any() })
        .padding(vertical = style.space("xs", 7))) {
        SongNumber(number, numberWidth, active)
        Box(Modifier.size(52.dp)) {
            Cover(song, Modifier.matchParentSize(), themed = true)
            if (gestures != null && selecting && select != null) SongSelectionBadge(gestures, checked)
        }
        Column(Modifier.weight(1f).padding(horizontal = style.space("sm", 11))) {
            SongTitle(song.title, if (active || checked) c.primary else c.onSurface)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (LocalAudioCandidates.current?.contains(song) == true) {
                    Text("本机", Modifier.padding(end = 5.dp)
                        .semantics { contentDescription = "本机匹配，播放前核对文件" }
                        .background(c.secondaryContainer, RoundedCornerShape(4.dp)).padding(horizontal = 4.dp),
                        color = c.onSecondaryContainer, fontSize = 10.sp, lineHeight = 15.sp, maxLines = 1)
                }
                if (song.vipBadge) Text("VIP", Modifier.padding(end = 5.dp)
                    .background(c.primary.copy(alpha = .12f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp),
                    color = c.primary, fontWeight = FontWeight.Medium, fontSize = 10.sp, lineHeight = 15.sp)
                if (missing) Text("无法读取 · 重新选择文件", color = c.error,
                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                else if (!table && showCredits && links != null && onLink != null)
                    CatalogByline(links, onLink, Modifier.weight(1f))
                else if (!table) Subtitle(listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · ")
                    .ifBlank { if (song.uri != null) "本地音乐" else "未知歌手" })
            }
        }
        if (table) {
            CatalogCredits(song, links, onLink)
            Box(Modifier.width(columnDuration), contentAlignment = Alignment.Center) { SongDuration(song.durationMs) }
        } else if (showDuration) SongDuration(song.durationMs)
        Box(if (table) Modifier.size(48.dp) else Modifier, contentAlignment = Alignment.Center) {
            if (checked) PageIcon(Icons.Default.Check, "已选择", tint = c.primary)
            else if (inlineFavorite != null && !selecting) inlineFavorite()
            else if (favorite) PageIcon(Icons.Default.Favorite, "已喜欢", tint = c.primary)
        }
        Box(Modifier.size(48.dp).rowMenuClick { menu = Any() }, contentAlignment = Alignment.Center) {
            PageIcon(Icons.Default.MoreVert, "更多操作")
            val token = menu
            if (token != null) key(token) {
                ActionSheet("歌曲操作", { menu = null }, song) {
                    fun act(block: () -> Unit) {
                        if (menu === token) {
                            menu = null
                            block()
                        }
                    }
                    val queue = rememberSongQueueActions(song, dismiss = { if (menu === token) menu = null }, current = {
                        menu === token && model.canEditQueue(song)
                    }, enqueue = { model.playNext(listOf(song)) }, unavailable = {
                        model.notify("播放队列已变化，请重新打开菜单")
                    })
                    MenuGrid(buildList {
                        add(queue.next)
                        if (cloudLike) {
                            add(MenuAction("添加到歌单", MenuIcons.addPlaylist) {
                                act { model.prompt = PlaylistPrompt.Choose(listOf(song)) }
                            })
                            add(MenuAction(if (favorite) "从我喜欢移除" else "加入我喜欢",
                                if (favorite) Icons.Default.Favorite else MenuIcons.favorite) {
                                act { model.favorite(song, favorite) }
                            })
                        }
                        add(MenuAction(if (liked) "取消本机喜欢" else "加入本机喜欢",
                            if (cloudLike) MenuIcons.disc else if (liked) Icons.Default.Favorite else MenuIcons.favorite) {
                            act { model.favoriteLocally(song, liked) }
                        })
                        if (select != null) add(MenuAction(if (selected) "取消选中" else "多选", MenuIcons.multi) {
                            act(select)
                        })
                        if (song.shareText() != null) add(MenuAction("分享歌曲信息", MenuIcons.share) {
                            act { context.shareSong(song, model) }
                        })
                    })
                    queue.hint?.let { MenuRow(it) }
                    MenuSection("歌曲相关")
                    MenuGrid(buildList {
                        add(MenuAction("歌曲资料", SettingsIcons.about) { act { model.songInfo = song } })
                        if (links != null && onLink != null) {
                            if (links.artistLabel != null) {
                                add(MenuAction("查看歌手", MenuIcons.artist) { act { onLink(Kind.ARTIST) } })
                            }
                            if (links.album != null) {
                                add(MenuAction("查看专辑", MenuIcons.disc) { act { onLink(Kind.ALBUM) } })
                            }
                        }
                        val lyrics = LyricTarget.fixed(song)
                        if (lyrics.valid(model.owner, null)) add(MenuAction("歌词版本", SettingsIcons.lyrics) {
                            act { model.openLyrics(lyrics) }
                        })
                        if (!inVersions && song.canOpenCatalogue()) add(MenuAction("其他版本", MenuIcons.music) {
                            act { model.songPanel.open(song, SongTab.VERSIONS) }
                        })
                        if (song.canReadComments()) add(MenuAction("查看评论", MenuIcons.comment) {
                            act { model.showSongComments(song) }
                        })
                        if (song.canFindTitle()) add(MenuAction("查找同名歌曲", MenuIcons.search) {
                            act { find(song.title) }
                        })
                    })
                    val edits = buildList {
                        if (recover != null) add(MenuAction("重新选择文件", MenuIcons.folder, !model.scanning) {
                            act { recover(song) }
                        })
                        queue.remove?.let { add(it) }
                        if (playlist?.editable == true && playlist.kind != "favorite") {
                            add(MenuAction("从此歌单移除", MenuIcons.remove, destructive = true) {
                                act { model.prompt = PlaylistPrompt.Confirm(PlaylistChange.Edit(playlist, listOf(song), true)) }
                            })
                        }
                        if (allowRemove) add(MenuAction("从列表移除，保留文件", MenuIcons.remove, destructive = true) {
                            act { model.forget(song) }
                        })
                    }
                    if (edits.isNotEmpty()) MenuCard { edits.forEach { MenuRow(it) } }
                }
            }
        }
    }
}

/** The source list may temporarily leave composition when a wide window folds into one pane.
 * Keep selections in memory only. Never put an unbounded set of row IDs in the activity bundle.
 */
internal class SongListInput(
    val filter: MutableState<String>, val selected: MutableState<Set<String>>,
    val matchedOnly: MutableState<Boolean> = mutableStateOf(false)
) {
    fun changeFilter(value: String) {
        if (filter.value == value) return
        selected.value = emptySet()
        filter.value = value
    }

    fun clearFilters() {
        selected.value = emptySet()
        filter.value = ""
        matchedOnly.value = false
    }
}

internal val LocalSelectionBackEnabled = compositionLocalOf { true }

@Composable
internal fun rememberSongListInput(
    key: Any, initial: String = "", selection: MutableState<Set<String>>? = null,
    initialMatchedOnly: Boolean = false
): SongListInput {
    val filter = rememberSaveable(key) { mutableStateOf(initial) }
    val matched = rememberSaveable(key) { mutableStateOf(initialMatchedOnly) }
    return remember(key, filter, selection) { SongListInput(filter, selection ?: mutableStateOf(emptySet()), matched) }
}

/** Full-list playback follows the chosen direction. Bulk actions use only visible occurrences. */
@OptIn(ExperimentalLayoutApi::class, kotlinx.coroutines.FlowPreview::class)
@Composable
internal fun SongList(model: BrowseModel, tracks: List<Track>, likes: List<Track>, find: (String) -> Unit,
             shelf: String, position: LazyListState, header: @Composable () -> Unit,
             source: SongListInput? = null,
             playback: StateFlow<PlaybackState> = Playback.state,
             extraRows: LazyListScope.() -> Unit = {}, recovery: ((Track) -> Unit)? = null,
             favoriteSource: SongFavorites? = null,
             footer: @Composable () -> Unit = {}) {
    val page = model.catalogPage?.takeIf { it.sheet.key == shelf }
    val collectionPlayback = usesCollectionPlayback(page?.sheet?.kind, shelf == "${model.owner}:hearts")
    val partial = page != null && model.detail.more
    val revision = page?.filterRevision ?: 0
    val input = source ?: if (page == null) rememberSongListInput(shelf) else remember(page, revision) {
        // A detail belongs to this window's browser, never to a restored account's Bundle.
        SongListInput(mutableStateOf(page.filter), mutableStateOf(emptySet()), mutableStateOf(page.filterMatchedOnly))
    }
    val filter by input.filter
    val order = model.ordering(shelf)
    val sort = order.value
    val membership = model.accountMusic
    val playlist = when {
        membership?.editable != true -> null
        shelf == "${model.owner}:hearts" && membership.verified -> membership.favorite
        model.sheet?.key == shelf && model.sheet?.kind == Kind.USER && !model.detail.loading && model.detail.error == null ->
            membership.lists.firstOrNull { it.listId == model.sheet?.item?.id }
        else -> null
    }
    val unavailable = remember(tracks) { tracks.count { it.unavailable } }
    val recover = if (shelf == "local") recovery ?: rememberAudioRecovery(model) else null
    val live = playback.collectAsStateWithLifecycle()
    val current by remember(live) { derivedStateOf(structuralEqualityPolicy()) { live.value.current } }
    val failedId by remember(live) { derivedStateOf(structuralEqualityPolicy()) { live.value.failed?.id } }
    val ordered = remember(tracks, sort) { sort.arrange(tracks) }
    val candidates = LocalAudioCandidates.current
    val activeCandidates by rememberUpdatedState(candidates)
    val matchedCount = remember(tracks, candidates) {
        if (candidates == null || candidates.recordings == 0) 0 else tracks.count { it in candidates }
    }
    var matchedOnly by input.matchedOnly
    // Saved lists can be replaced by a newer revision immediately after opening a
    // filtered directory hit. Never broaden such a selection behind the user's back.
    val savedList = shelf == "${model.owner}:hearts" || shelf.snapshotKindFor(model.owner) != null
    LaunchedEffect(shelf, candidates, tracks.isEmpty(), matchedOnly) {
        if (matchedOnly && !savedList && candidates?.files == 0 && tracks.isNotEmpty()) {
            input.selected.value = emptySet()
            matchedOnly = false
        }
    }
    val onlyMatched = matchedOnly
    val filtered = onlyMatched || filter.isNotBlank()
    val visibleRows = remember(ordered, filter, onlyMatched, candidates) {
        val query = if (filter.isBlank()) null else CreditQuery(filter)
        if (!filtered) ordered else ordered.filter {
            (!onlyMatched || candidates?.contains(it.value) == true) &&
                (query == null || query.matches(it.value))
        }
    }
    val rows = remember(visibleRows) { visibleRows.map { it.value } }
    val reveal = rememberSongReveal(position, input, sort, filter, onlyMatched, rows)
    val selection = rememberSongSelection(input, tracks, rows)
    val filteredSongs = remember(selection.visible, filtered) {
        if (filtered) selection.visible.chosen(selection.visible.ids) else emptyList()
    }
    val selected = selection.ids
    val chosen = selection.songs
    val allowAdd = remember(selection, model.signedIn) {
        model.signedIn && chosen.isNotEmpty() && chosen.all { it.libraryHash != null }
    }
    val allowRemove = playlist?.editable == true
    val displayedPage = model.libraryPage
    val displayedSort = sort
    fun stillVisible() = selection.current && displayedSort == order.value &&
        onlyMatched == matchedOnly &&
        (!onlyMatched || activeCandidates === candidates) && when {
        page != null -> model.catalogPage === page && model.detail.tracks === tracks
        model.libraryPage != displayedPage -> false
        shelf == "${model.owner}:hearts" -> model.accountMusic?.hearts === tracks
        else -> true
    }
    fun batch(action: SongBatchAction) {
        if (chosen.isEmpty() || !stillVisible()) return
        when (action) {
            SongBatchAction.Play -> {
                model.playAll(chosen)
                selection.clear()
            }
            SongBatchAction.Next -> {
                model.playNext(chosen)
                selection.clear()
            }
            SongBatchAction.Add -> if (allowAdd) model.prompt = PlaylistPrompt.Choose(chosen)
            SongBatchAction.Remove -> if (playlist?.editable == true && membership === model.accountMusic &&
                (page == null || !model.detail.loading && model.detail.error == null)) {
                model.prompt = PlaylistPrompt.Confirm(PlaylistChange.Edit(playlist, chosen, true))
            }
        }
    }
    if (page != null) {
        var restored by remember(page, revision, position) { mutableStateOf(false) }
        val pendingIndex = onlyMatched && candidates == null
        val ambiguous by rememberUpdatedState(selection.visible.ambiguous)
        LaunchedEffect(page, revision, position, rows, filter, onlyMatched, pendingIndex,
            model.detail.loading, model.detail.more, model.detail.error) {
            if (restored) return@LaunchedEffect
            if (page.filter != filter || page.filterMatchedOnly != onlyMatched ||
                position.firstVisibleItemIndex != 0 || position.firstVisibleItemScrollOffset != 0 ||
                page.songIndex == 0 && page.songOffset == 0) {
                restored = true
                return@LaunchedEffect
            }
            // New lists can pass through an empty first frame, a snapshot, partial pages
            // and a refreshed list. Do not clamp a deep bookmark to a temporary short page.
            if (pendingIndex || tracks.isEmpty() && (model.detail.loading || model.detail.error != null)) {
                return@LaunchedEffect
            }
            // Two header slots precede the tracks. Re-anchor by occurrence after a concurrent edit.
            val exact = page.songAnchor?.takeUnless { it in ambiguous }
                ?.let { id -> rows.indexOfFirst { it.id == id } } ?: -1
            if (exact < 0 && page.songIndex > 1 && (model.detail.loading || model.detail.more)) return@LaunchedEffect
            val index = if (exact >= 0) exact + 2 else page.songIndex.coerceAtMost(rows.size + 1)
            position.scrollToItem(index, page.songOffset)
            restored = true
        }
        val visible by rememberUpdatedState(rows)
        DisposableEffect(page, position, revision, input) {
            val capture: () -> Unit = capture@{
                if (page.filterRevision != revision) return@capture
                // Closing before a pending read completes must not overwrite the last visit.
                if (!restored && page.filter == filter && page.filterMatchedOnly == input.matchedOnly.value &&
                    position.firstVisibleItemIndex == 0 && position.firstVisibleItemScrollOffset == 0) return@capture
                page.filter = filter
                page.filterMatchedOnly = input.matchedOnly.value
                page.songIndex = position.firstVisibleItemIndex
                page.songOffset = position.firstVisibleItemScrollOffset
                page.songAnchor = visible.getOrNull(page.songIndex - 2)?.id?.takeIf { it.isNotBlank() && it !in ambiguous }
            }
            page.captureSongs = capture
            onDispose {
                if (page.captureSongs === capture) {
                    capture()
                    page.captureSongs = null
                }
            }
        }
    }
    val favorites = remember(likes) { likes.map { it.id }.toSet() }
    val hearts = favoriteSource ?: if (tracks.isNotEmpty()) rememberSongFavorites(model) else null
    val locate = remember(rows, current) { rows.currentOccurrence(current) }
    fun rowKey(index: Int, song: Track): String =
        if (song.id in selection.visible.ambiguous) "duplicate:$index:${song.id}" else song.id
    val navigation = remember(position, shelf, rows, locate, selection.visible.ambiguous) {
        SongListNavigation(locate, rows.getOrNull(locate)?.let { rowKey(locate, it) })
    }
    fun toggle(id: String) {
        if (stillVisible()) selection.toggle(id)
    }
    androidx.activity.compose.BackHandler(selected.isNotEmpty() && LocalSelectionBackEnabled.current) {
        selection.clear()
    }
    // Keep requesters only for composed occurrences. Avoid scrolling a long list back
    // to the original selection if the user has since moved away from it.
    val focusRows = remember(input) { mutableMapOf<String, FocusRequester>() }
    val filterFocus = remember(input) { FocusRequester() }
    val searchButton = remember(input) { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val mode = LocalInputModeManager.current
    var searchOpen by remember(input) { mutableStateOf(filter.isNotEmpty() || onlyMatched) }
    var origin by remember(input) { mutableStateOf<SongSearchOrigin?>(null) }
    var focusSearch by remember(input) { mutableStateOf(false) }
    // Queries can also arrive from a saved list or an external directory hit.
    val showEditor = searchOpen || filter.isNotEmpty()
    // Opening the IME may shrink the list after Compose has already revealed the editor.
    // Watch only that first resize. Let manual scrolling win and never recenter while typing.
    val minimumResult = with(LocalDensity.current) { 80.dp.roundToPx() }
    val animateSearch = LocalPlayerMotion.current && motionDuration(180) > 0
    LaunchedEffect(input, focusSearch) {
        if (!focusSearch) return@LaunchedEffect
        try {
            val room = withTimeoutOrNull(1_500) {
                snapshotFlow {
                    val view = position.layoutInfo
                    val bar = view.visibleItemsInfo.firstOrNull { it.index == 1 }
                    if (bar != null && !position.isScrollInProgress && position.canScrollForward &&
                        position.firstVisibleItemIndex == 0) view.viewportEndOffset - bar.offset - bar.size else null
                    // Moving during an IME resize competes with the platform's focus scroll.
                }.debounce(120).first { it != null && it < minimumResult }
            }
            if (room != null) {
                if (animateSearch) position.animateScrollToItem(1) else position.scrollToItem(1)
            }
        } finally {
            focusSearch = false
        }
    }
    fun openSearch(reveal: Boolean) {
        if (!stillVisible()) return
        if (origin == null) origin = SongSearchOrigin(position.firstVisibleItemIndex,
            position.firstVisibleItemScrollOffset, input.filter.value)
        if (reveal) position.requestScrollToItem(1)
        searchOpen = true
        focusSearch = true
    }
    fun closeSearch(returning: Boolean = false) {
        focusSearch = false
        val saved = origin
        origin = null
        input.changeFilter(if (returning) saved?.query.orEmpty() else "")
        searchOpen = false
        if (mode.inputMode == InputMode.Keyboard && position.layoutInfo.visibleItemsInfo.any { it.index == 1 }) {
            searchButton.requestFocus()
        } else focusManager.clearFocus()
        if (saved != null && (returning || saved.query.isEmpty())) {
            position.requestScrollToItem(saved.index, saved.offset)
        }
    }
    // MainActivity routes an unhandled hardware Escape through the same back dispatcher.
    // Once Escape cleared the text, the next key must still reach the keyboard drawer.
    val keyboardDrawer = mode.inputMode == InputMode.Keyboard && filter.isEmpty() &&
        (LocalOnBackPressedDispatcherOwner.current as? MainActivity)?.detailEscape != null
    androidx.activity.compose.BackHandler(origin != null && selected.isEmpty() && !keyboardDrawer &&
        LocalSelectionBackEnabled.current) {
        closeSearch(returning = true)
    }
    fun changeOrder(next: SongOrder) {
        if (!stillVisible()) return
        if (next != sort) input.selected.value = emptySet()
        order.choose(next)
    }
    fun playWhole() {
        if (stillVisible()) model.playAll(if (collectionPlayback) tracks else ordered.map { tracks[it.index] })
    }
    fun playResults() {
        if (filtered && filteredSongs.isNotEmpty() && stillVisible()) model.playAll(filteredSongs)
    }
    SongSelectionFrame(selection, filtered, allowAdd, allowRemove, ::batch,
        top = rememberSongTop(position, navigation.header), returnFocus = {
        val visible = position.layoutInfo.visibleItemsInfo
        val ids = visible.mapNotNull { it.key as? String }.filter { it in focusRows }
        val id = ids.firstOrNull { it in selected } ?: ids.firstOrNull()
        if (id != null) focusRows[id]?.requestFocus()
        else if (visible.any { it.index == 1 } && tracks.isNotEmpty()) {
            (if (showEditor) filterFocus else searchButton).requestFocus()
        }
    }) {
        FilteredSongTable(input, position, tracks.size, navigation, selection, rows, hearts,
            shelf == "${model.owner}:liked", ::stillVisible, toolbar = {
                val title = page?.info?.title?.takeIf { it.isNotBlank() }
                    ?: page?.sheet?.item?.title?.takeIf { it.isNotBlank() } ?: when (shelf) {
                    "local" -> "本地音乐"
                    "${model.owner}:liked" -> "本机喜欢"
                    "${model.owner}:hearts" -> "我喜欢"
                    "${model.owner}:recent" -> "最近播放"
                    else -> page?.sheet?.kind?.label ?: "我的音乐"
                }
                SongBar(if (filtered) "筛选结果 · ${filteredSongs.size} 首" else title,
                    play = { if (filtered) playResults() else playWhole() },
                    canPlay = if (filtered) filteredSongs.isNotEmpty() else ordered.size > unavailable) {
                    OrderMenu(order, compact = true, choose = ::changeOrder)
                    IconButton({ openSearch(true) }) { PageIcon(Icons.Default.Search, "查找列表歌曲") }
                }
            }) { numberWidth, duration, credits ->
            item { Column(Modifier.songJumpAnchor(navigation.header).focusable()) { header() } }
            item {
                if (tracks.isNotEmpty()) {
                    if (unavailable > 0) Text(
                        "有 $unavailable 项暂不可用，播放时自动跳过。本次列表不写入离线快照。",
                        Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // Keep a short play action on the smallest phones, leaving space for search.
                    val compact = !credits
                    val textAction = if (compact) Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        else Modifier.heightIn(min = 48.dp)
                    SongSearchActions(showEditor, searchButton, compact, toggle = {
                        if (showEditor) closeSearch() else openSearch(false)
                    }) { tight ->
                        if (selected.isEmpty()) {
                            val descending = sort == SongOrder.Descending
                            val shortPlay = tight && !partial && unavailable == 0
                            Button(::playWhole,
                                enabled = ordered.size > unavailable,
                                contentPadding = PaddingValues(horizontal = if (shortPlay) 6.dp else if (compact) 10.dp else 14.dp)) {
                                PageIcon(ActionIcons.play, if (shortPlay) "播放全部" else null, Modifier.padding(end = 4.dp))
                                val count = ordered.size - unavailable
                                Text(when {
                                    shortPlay -> "$count"
                                    partial -> "播放已加载 $count 首"
                                    unavailable > 0 -> "播放 $count 首"
                                    else -> "播放全部 $count"
                                })
                            }
                            TextButton({ changeOrder(if (descending) SongOrder.Ascending else SongOrder.Descending) },
                                textAction, contentPadding = PaddingValues(horizontal = if (compact) 4.dp else 8.dp)) {
                                PageIcon(if (descending) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                    null, Modifier.padding(end = 4.dp))
                                Text(if (descending) "正序" else "倒序")
                            }
                            TextButton({ if (stillVisible()) selection.all() },
                                modifier = textAction, enabled = selection.visible.ids.isNotEmpty(),
                                contentPadding = if (compact) PaddingValues(horizontal = 6.dp)
                                    else ButtonDefaults.TextButtonContentPadding) {
                                Text(if (filtered) "全选结果" else if (partial) "全选已加载" else "全选")
                            }
                        } else {
                            Subtitle("更改筛选或排序将取消选择")
                        }
                        OrderMenu(order, compact = compact, choose = ::changeOrder)
                    }
                    if (matchedCount > 0 || onlyMatched) {
                        FilterChip(onlyMatched, {
                            if (stillVisible()) {
                                input.selected.value = emptySet()
                                matchedOnly = !onlyMatched
                            }
                        }, label = { Text(when {
                            candidates == null -> "本机匹配待核对 · 显示全部"
                            onlyMatched -> "本机匹配 $matchedCount · 显示全部"
                            else -> "本机匹配 $matchedCount"
                        }) })
                    }
                    order.problem?.let { reason ->
                        Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    val pendingLocal = onlyMatched && candidates == null
                    val duration = if (LocalPlayerMotion.current) motionDuration(180) else 0
                    val panel = if (duration > 0) Modifier.animateContentSize(tween(duration)) else Modifier
                    Column(Modifier.fillMaxWidth().then(panel)) {
                        if (showEditor || onlyMatched) {
                            SongFilterField(input, rows.size, tracks.size, partial, pendingLocal, filterFocus,
                                showEditor)
                            if (filtered && filteredSongs.isNotEmpty() && selected.isEmpty()) {
                                FilledTonalButton(::playResults) {
                                    PageIcon(ActionIcons.play, null, Modifier.padding(end = 6.dp))
                                    Text("播放这 ${filteredSongs.size} 首")
                                }
                            }
                            if (showEditor && focusSearch) LaunchedEffect(input) { filterFocus.requestFocus() }
                        }
                    }
                }
            }
            itemsIndexed(rows, key = ::rowKey, contentType = { _, _ -> "song" }) { index, _ ->
                // Sorting and filtering can reuse structurally equal rows after revalidation.
                // Resolve the exact occurrence in this snapshot for identity-checked actions.
                val sourceIndex = visibleRows[index].index
                val song = tracks[sourceIndex]
                val anchor = if (index == locate) Modifier.songJumpAnchor(navigation.current) else Modifier
                val row = if (song.id !in selection.visible.ids) anchor else {
                    val requester = remember(song.id) { FocusRequester() }
                    DisposableEffect(focusRows, requester) {
                        focusRows[song.id] = requester
                        onDispose { focusRows.remove(song.id, requester) }
                    }
                    anchor.focusRequester(requester)
                }
                val link: ((Kind) -> Unit)? = if (selected.isNotEmpty() || shelf == "local" ||
                    page?.sheet?.kind == Kind.CLOUD) null else { target ->
                    if (stillVisible() && input.selected.value.isEmpty() &&
                        (page == null || page.artistSection == ArtistSection.HOT)) {
                        model.openSongLink(song, target, page)
                    }
                }
                SongRow(song, model, song.recordingId in favorites, find, song.id in selected,
                    if (song.id in selection.visible.ids) ({ toggle(song.id) }) else null, shelf == "local",
                    active = index == locate, playlist = playlist, number = sourceIndex + 1, slot = index,
                    swipeCurrent = { stillVisible() && input.selected.value.isEmpty() },
                    numberWidth = numberWidth, showDuration = duration,
                    modifier = row.songReveal(reveal.value, index + 2),
                    recover = if (selected.isEmpty()) recover else null, failedLocalPlay = failedId == song.id,
                    onLink = link, showCredits = credits, selecting = selected.isNotEmpty(),
                    inlineFavorite = if (duration && hearts != null && selected.isEmpty()) {
                        { SongFavorite(song, hearts, shelf == "${model.owner}:liked") {
                            stillVisible() && input.selected.value.isEmpty()
                        } }
                    } else null) {
                    if (!stillVisible()) return@SongRow
                    if (selected.isNotEmpty()) toggle(song.id)
                    else if (collectionPlayback) model.playFromCollection(shelf, tracks, song)
                    else model.play(song)
                }
            }
            extraRows()
            item { footer() }
        }
    }
}
