package cn.flc.bk.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.IconButton
import cn.flc.bk.TextButton
import cn.flc.bk.Catalog
import cn.flc.bk.GestureHint
import cn.flc.bk.PaneAlertDialog
import cn.flc.bk.R
import cn.flc.bk.RevealColumn
import cn.flc.bk.SongArtist
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.abs

private fun PlaybackState.forPanel() = copy(positionMs = 0, durationMs = 0, playing = false)

/** Move one live panel between the sheet and pinned slot. Saveable fields and the lazy list survive rotation. */
@Composable
internal fun rememberQueuePane(
    onClose: () -> Unit, onDetails: (Track) -> Unit,
    membership: (Track) -> QueueMembership, onLibrary: (Track, QueueLibraryAction) -> Unit,
    onFindTitle: (String) -> Boolean, onShare: (Track) -> Boolean,
    onArtist: ((Track, SongArtist) -> Unit)? = null
): @Composable (Modifier) -> Unit {
    val close by rememberUpdatedState(onClose)
    val details by rememberUpdatedState(onDetails)
    val lookup by rememberUpdatedState(membership)
    val library by rememberUpdatedState(onLibrary)
    val artist by rememberUpdatedState(onArtist)
    val find by rememberUpdatedState(onFindTitle)
    val share by rememberUpdatedState(onShare)
    return remember {
        movableContentOf<Modifier> { modifier ->
            QueuePane({ close() }, { details(it) }, modifier, { lookup(it) },
                { song, action -> library(song, action) }, artist, { find(it) }, { share(it) })
        }
    }
}

/** Validate against the current service snapshot at click time. A removed occurrence must
 * not dispatch a second positional command while the service is still starting.
 */
@Composable
private fun QueuePane(
    onClose: () -> Unit, onDetails: (Track) -> Unit, modifier: Modifier,
    membership: (Track) -> QueueMembership, onLibrary: (Track, QueueLibraryAction) -> Unit,
    onArtist: ((Track, SongArtist) -> Unit)?, onFindTitle: (String) -> Boolean, onShare: (Track) -> Boolean
) {
    val playback = Playback.state.collectAsStateWithLifecycle()
    // Capture this frame, not a delegated read that would resolve to a newer queue on click.
    val state = remember(playback) {
        derivedStateOf(structuralEqualityPolicy()) { playback.value.forPanel() }
    }.value
    val session = remember { Catalog.active.value }
    fun available() = session != null && session.isCurrentSession()
    fun liveQueue() = if (available() && !Playback.waitingForService()) Playback.state.value else null
    fun accepts(row: QueueRow) = liveQueue()?.let { state.acceptsQueueAction(it, row, checkPriority = true) } == true
    QueueContent(state, onClose, modifier, onClear = {
        val live = Playback.state.value
        if (available() && !Playback.waitingForService() && state.queueRevision == live.queueRevision &&
            state.queue == live.queue && state.upcoming == live.upcoming) {
            Playback.clear()
            onClose()
        }
    }, onEdit = { action ->
        if (available()) Playback.editQueue(state, action)
    }, membership = membership, onLibrary = { row, action ->
        val valid = accepts(row)
        if (valid) onLibrary(row.song, action)
        valid
    }, onArtist = onArtist?.let { open ->
        { row: QueueRow, artist: SongArtist -> if (accepts(row)) open(row.song, artist) }
    }, onFindTitle = { row ->
        state.findQueueTitle(row, liveQueue(), onFindTitle)
    }, onShare = { row ->
        state.shareQueueSong(row, liveQueue(), onShare)
    }) { row, action ->
        val edit = action == QueueAction.Enqueue || action == QueueAction.Cancel || action == QueueAction.Remove
        if (available() && (action == QueueAction.Details || !Playback.waitingForService()) &&
            state.acceptsQueueAction(Playback.state.value, row, edit)) {
            when (action) {
                QueueAction.Play -> Playback.playAt(row.index)
                QueueAction.Details -> onDetails(row.song)
                QueueAction.Enqueue -> if (state.pending != null || state.failed != null) Playback.enqueueNext(row.song)
                    else Playback.editQueue(state, QueueEdit.Insert(row.song))
                QueueAction.Cancel -> if (state.pending != null || state.failed != null) Playback.cancelNext(row.song)
                    else Playback.editQueue(state, QueueEdit.Withdraw(row.song))
                QueueAction.Remove -> if (state.pending != null || state.failed != null) Playback.remove(row.index)
                    else Playback.editQueue(state, QueueEdit.Remove(row.index))
            }
        }
    }
}

/** Share one queue between the handset sheet and the side panel. Keep the unfiltered
 * scroll position separate, including when a search returns no rows.
 */
@Composable
internal fun QueueContent(
    state: PlaybackState, onClose: () -> Unit, modifier: Modifier, onClear: () -> Unit,
    membership: (Track) -> QueueMembership = { QueueMembership() },
    onLibrary: (QueueRow, QueueLibraryAction) -> Boolean = { _, _ -> false },
    onArtist: ((QueueRow, SongArtist) -> Unit)? = null,
    onFindTitle: ((QueueRow) -> Boolean)? = null,
    onShare: ((QueueRow) -> Boolean)? = null,
    onEdit: ((QueueEdit) -> Unit)? = null,
    onAction: (QueueRow, QueueAction) -> Unit
) {
    val active = LocalQueueActive.current
    val placement = LocalQueuePlacement.current
    val palette = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalInputModeManager.current
    val ime = LocalSoftwareKeyboardController.current
    var term by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val source = remember(state.queue) { QueueRows(state.queue) }
    // A cancellation and re-insertion can collapse to identical lists between two frames.
    val priorities = remember(source, state.upcoming, state.queueRevision, state.priorityRows) {
        source.priorities(state.upcoming, state.priorityRows)
    }
    var clearing by remember(active, source, priorities) { mutableStateOf(false) }
    val query = term.trim()
    val rows = matchingRows(source, query)
    val prefix = if (query.isEmpty()) priorities.prefix else 0
    val current = rows?.queuePosition(state.currentIndex, prefix)
    val original = source.all.queuePosition(state.currentIndex, priorities.prefix)
    val mainList = rememberLazyListState(initialFirstVisibleItemIndex = original ?: 0)
    val resultsList = rememberSaveable(query, saver = LazyListState.Saver) { LazyListState() }
    val list = if (query.isEmpty()) mainList else resultsList
    var manualScroll by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(mainList) {
        mainList.interactionSource.interactions.collect { if (it is DragInteraction.Start) manualScroll = true }
    }
    val motion = LocalPlayerMotion.current && !state.lowPower
    val window = LocalWindowInfo.current
    val context = remember(active, placement, source, priorities, query, searching) { Any() }
    val latest by rememberUpdatedState(context)
    val lookup by rememberUpdatedState(membership)
    val submit by rememberUpdatedState(onLibrary)
    val open by rememberUpdatedState(onArtist)
    val find by rememberUpdatedState(onFindTitle)
    val share by rememberUpdatedState(onShare)
    val inSearch = searching
    // The button and editor are mutually exclusive. A movable pinned queue can lose its
    // layout before the old composition's frame callback or a second Ctrl+F is delivered.
    val searchFocus = remember(inSearch) { FocusRequester() }
    var searchBounds by remember(inSearch) { mutableStateOf<LayoutCoordinates?>(null) }
    var editing by remember(inSearch) { mutableStateOf(false) }
    val searchTarget = Modifier.focusRequester(searchFocus).onPlaced { searchBounds = it }
    fun focusSearchTarget() {
        if (inSearch == searching && searchBounds?.isAttached == true && window.isWindowFocused) {
            searchFocus.requestFocus()
        }
    }
    val available: () -> Boolean = remember(context) {
        { active && scope.isActive && latest === context && inSearch == searching && term.trim() == query }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase by lifecycle.currentStateAsState()
    fun canOpenAction() = available() && !clearing && lifecycle.currentState == Lifecycle.State.RESUMED
    val canEdit = active && onEdit != null && !searching && !clearing && state.pending == null &&
        state.failed == null && phase == Lifecycle.State.RESUMED
    fun edit(action: QueueEdit) {
        if (canEdit && canOpenAction() && !searching) onEdit?.invoke(action)
    }
    val findTitle: ((QueueRow) -> Boolean)? = if (onFindTitle == null || phase != Lifecycle.State.RESUMED)
        null else remember(context, lifecycle) { { row: QueueRow -> canOpenAction() && find?.invoke(row) == true } }
    val shareSong: ((QueueRow) -> Boolean)? = if (onShare == null || phase != Lifecycle.State.RESUMED)
        null else remember(context, lifecycle) { { row: QueueRow -> canOpenAction() && share?.invoke(row) == true } }
    val artist: ((QueueRow, SongArtist) -> Unit)? = if (onArtist == null) null else remember(context) {
        { row: QueueRow, credit: SongArtist ->
            if (available() && credit in row.song.playerArtists()) open?.invoke(row, credit)
        }
    }
    val library = remember(context) {
        QueueLibrary(
            current = available,
            membership = { lookup(it) },
            submit = { row, action -> submit(row, action) }
        )
    }
    var focusTarget by remember(context) { mutableIntStateOf(-1) }
    var queueFocused by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    var width by remember { mutableIntStateOf(0) }
    var height by remember { mutableIntStateOf(0) }
    val touch = remember(context, width, height, state.playbackTurn, state.currentIndex) { QueueTouch() }
    val compact = density.fontScale > 1.3f || width < with(density) { 310.dp.roundToPx() }
    val short = height < with(density) { 260.dp.roundToPx() }
    val dispatch: (QueueRow, QueueAction) -> Unit = { row, action ->
        if (active && latest === context && term.trim() == query) onAction(row, action)
    }
    fun exitSearch() {
        if (searching) focus.clearFocus()
        term = ""
        searching = false
    }
    fun jump(index: Int, target: LazyListState = list, center: Boolean = false, byKey: Boolean = false) {
        ime?.hide()
        scope.launch {
            withFrameNanos { }
            if (target === list && latest !== context) return@launch
            target.jumpToRow(index, center, motion)
            if (byKey && latest === context && window.isWindowFocused) {
                focusTarget = when {
                    index == 0 && prefix > 0 -> 1
                    index == prefix - 1 -> prefix
                    else -> index
                }
            }
        }
    }
    fun locate() {
        manualScroll = false
        if (current != null) jump(current, center = true)
        else if (original != null && rows != null) {
            exitSearch()
            jump(original, mainList, center = true)
        }
    }
    QueueBackHandler(active && !searching, onClose)
    BackHandler(enabled = active && searching, onBack = ::exitSearch)
    LaunchedEffect(active, searching, placement, LocalConfiguration.current.screenWidthDp) {
        if (!active) {
            if (queueFocused) focus.clearFocus()
            return@LaunchedEffect
        }
        snapshotFlow { window.isWindowFocused && searchBounds != null }.first { it }
        withFrameNanos { }
        if (inSearch || keyboard.inputMode == InputMode.Keyboard) focusSearchTarget()
    }
    // Follow a change only when the listener was already looking at the current song.
    // In particular, do not pull them away from the priority section, a menu or a search.
    val currentKey = source.all.getOrNull(state.currentIndex)?.key
    var previousKey by remember { mutableStateOf(currentKey) }
    LaunchedEffect(active, currentKey) {
        val before = previousKey
        previousKey = currentKey
        if (!active || manualScroll || touch.busy || searching || clearing || current == null || !window.isWindowFocused ||
            keyboard.inputMode == InputMode.Keyboard || mainList.isScrollInProgress) return@LaunchedEffect
        val visible = mainList.layoutInfo.visibleItemsInfo
        if ((before == null || visible.any { it.key == before }) && visible.none { it.key == currentKey }) {
            mainList.jumpToRow(current, center = true, motion)
        }
    }
    val shortcuts = if (!active) Modifier else Modifier
        .queueNavigation(!searching, list, source.all.size + prefix) { manualScroll = true; jump(it, byKey = true) }
        .playerInput(PlayerArea.Queue, searching) {
            when (it) {
                PlayerKey.Close -> if (searching) exitSearch() else onClose()
                PlayerKey.Search -> if (searching && inSearch) focusSearchTarget() else searching = true
                else -> Unit
            }
        }
    Column(modifier.fillMaxSize().onSizeChanged { width = it.width; height = it.height }
        .padding(horizontal = 12.dp).semantics { paneTitle = "播放队列" }
        .onFocusChanged { queueFocused = it.hasFocus }.then(shortcuts)) {
        if (!short) Spacer(Modifier.height(8.dp))
        if (!searching) Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.padding(start = 8.dp).weight(1f)) {
                Text(if (compact && density.fontScale > 1.3f) "队列" else "播放队列",
                    style = if (compact || short) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("共 ${source.all.size} 首", style = MaterialTheme.typography.bodySmall,
                    color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { searching = true }, modifier = searchTarget.size(PlayerTarget)) {
                Icon(Icons.Default.Search, "搜索队列", Modifier.size(PlayerGlyph))
            }
            IconButton(enabled = current != null, onClick = ::locate, modifier = Modifier.size(PlayerTarget)) {
                Icon(painterResource(R.drawable.bk_locate), "定位当前歌曲", Modifier.size(PlayerGlyph))
            }
            IconButton(onClick = onClose, modifier = Modifier.size(PlayerTarget)) {
                Icon(Icons.Default.Close, "关闭队列", Modifier.size(PlayerGlyph))
            }
        }
        if (searching) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = term, onValueChange = { value ->
                        if (value.length <= 256 && searching && active && latest === context) {
                            // A screen reader can set text while a result row still has focus.
                            // Transfer focus before filtering removes it. Otherwise Compose may
                            // start an input session with the new selection and the old layout.
                            if (!editing && value != term) focusSearchTarget()
                            term = value
                        }
                    },
                    singleLine = true, label = {
                        Text(rows?.let { "搜索队列 · ${it.size} 首" } ?: "正在筛选", maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    },
                    placeholder = { Text("歌曲、歌手或专辑", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingIcon = if (term.isEmpty()) null else ({
                        IconButton(onClick = { term = "" }, modifier = Modifier.size(PlayerTarget)) {
                            Icon(Icons.Default.Clear, "清除筛选", Modifier.size(PlayerGlyph))
                        }
                    }),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.weight(1f).then(searchTarget).onFocusChanged { editing = it.isFocused },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { ime?.hide() })
                )
                if (current != null) IconButton(onClick = ::locate, modifier = Modifier.size(PlayerTarget)) {
                    Icon(painterResource(R.drawable.bk_locate), "定位当前歌曲", Modifier.size(PlayerGlyph))
                }
                IconButton(onClick = ::exitSearch, modifier = Modifier.size(PlayerTarget)) {
                    Icon(Icons.Default.Close, "退出搜索", Modifier.size(PlayerGlyph))
                }
            }
            if (rows != null && current == null && original != null) {
                TextButton(onClick = ::locate) { Text("清除筛选并定位当前歌曲") }
            }
        }
        val actions = if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier
        if (!searching) Row(Modifier.fillMaxWidth().then(actions), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ manualScroll = true; jump(0) }, if (compact) Modifier.widthIn(min = 64.dp) else Modifier.weight(1f),
                enabled = source.all.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 2.dp)) {
                Icon(painterResource(R.drawable.bk_top), "回到队列顶部", Modifier.size(PlayerGlyph))
                Text(if (prefix > 0) "插播 ${priorities.rows.size}" else "回到顶部",
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            ModeButton(state)
            if (state.sessionActive) {
                if (active) ExitPlaybackButton(afterExit = onClose) else Spacer(Modifier.width(72.dp))
            }
            IconButton(enabled = source.all.isNotEmpty(), onClick = { clearing = true }, modifier = Modifier.size(PlayerTarget)) {
                Icon(Icons.Default.Delete, "清空播放队列", Modifier.size(PlayerGlyph))
            }
        }
        val status = state.error ?: state.loadingNotice(withTitle = true)
        if (status != null) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(status, Modifier.weight(1f).semantics { if (active) liveRegion = LiveRegionMode.Polite },
                    color = if (state.error == null) palette.primary else palette.error,
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (state.failed != null) TextButton(onClick = Playback::retry) { Text("重试") }
            }
        }
        if (rows == null || rows.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (rows == null) CircularProgressIndicator()
                else Text(if (source.all.isEmpty()) "还没有添加歌曲" else "没有匹配的歌曲", color = palette.onSurfaceVariant)
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                RevealColumn(state = list, modifier = Modifier.fillMaxSize().queuePullToClose(enabled = !searching)
                    .queueGestures(touch, list, prefix, rows.size, canEdit, onMove = {
                        manualScroll = true
                        edit(it)
                    }, onSwipe = { index ->
                        if (index < prefix) priorities.rows.getOrNull(index - 1)?.let { edit(QueueEdit.Withdraw(it.song)) }
                        else rows.getOrNull(index - prefix)?.let { edit(QueueEdit.Remove(it.index)) }
                    }), contentPadding = PaddingValues(bottom = 20.dp)) {
                    if (prefix > 0) {
                        item(key = "priorities") {
                            Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (state.mode == PlayMode.SINGLE) "手动切歌时优先播放" else "接下来播放",
                                    Modifier.weight(1f), color = palette.primary, style = MaterialTheme.typography.labelLarge)
                                if (onEdit != null) TextButton({ edit(QueueEdit.ClearPriorities) }, enabled = canEdit) {
                                    Text("清空插播", maxLines = 1, color = palette.error)
                                }
                                TextButton({ manualScroll = true; jump(prefix) }) {
                                    Text("全部歌曲")
                                    Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(PlayerGlyph))
                                }
                            }
                        }
                        itemsIndexed(priorities.rows, key = { _, row -> "priority:" + row.key }) { i, row ->
                            QueueGestureRow(i + 1, true, motion, touch, if (motion) Modifier.animateItem() else Modifier) { input ->
                                QueueSong(row, false, priorities, context, dispatch, library, artist, findTitle, shareSong,
                                    priorityEntry = true, compact = compact, touch = touch,
                                    modifier = input.focusAfterJump(focusTarget == i + 1) { focusTarget = -1 },
                                    moveUp = if (canEdit && i > 0) ({ edit(QueueEdit.Move(i, i - 1, true)) }) else null,
                                    moveDown = if (canEdit && i < priorities.rows.lastIndex)
                                        ({ edit(QueueEdit.Move(i, i + 1, true)) }) else null)
                            }
                        }
                        item(key = "all") { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                    }
                    itemsIndexed(rows, key = { _, row -> row.key }) { i, row ->
                        QueueGestureRow(i + prefix, false, motion, touch,
                            if (motion && !searching) Modifier.animateItem() else Modifier) { input ->
                            QueueSong(row, row.index == state.currentIndex, priorities, context, dispatch, library, artist, findTitle, shareSong,
                                priorityEntry = false, compact = compact, touch = touch,
                                modifier = input.focusAfterJump(focusTarget == i + prefix) { focusTarget = -1 },
                                moveUp = if (canEdit && i > 0) ({ edit(QueueEdit.Move(i, i - 1, false)) }) else null,
                                moveDown = if (canEdit && i < rows.lastIndex)
                                    ({ edit(QueueEdit.Move(i, i + 1, false)) }) else null)
                        }
                    }
                }
                if (touch.dragging) {
                    val row = if (touch.origin < prefix) priorities.rows.getOrNull(touch.origin - 1)
                        else rows.getOrNull(touch.origin - prefix)
                    if (row != null) QueueDragPreview(touch, row, list)
                } else if (canEdit && !touch.busy && !list.isScrollInProgress && !short) {
                    GestureHint("queue", "长按拖动排序，左滑移除或取消插播",
                        Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
                }
            }
        }
    }
    if (active && clearing) {
        PaneAlertDialog(
            onDismissRequest = { clearing = false },
            scrollBody = true, warning = true,
            title = { Text("清空播放队列？") },
            text = { Text("将停止当前播放，移除队列中的 ${source.all.size} 首歌曲和插播，保留音乐库和本地文件。") },
            confirmButton = {
                TextButton(onClick = {
                    clearing = false
                    if (latest === context) onClear()
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { clearing = false }) { Text("取消") } }
        )
    }
}

/** A pinned, off-screen row must not receive Enter after a keyboard jump. */
@Composable
private fun Modifier.focusAfterJump(requested: Boolean, done: () -> Unit): Modifier {
    if (!requested) return this
    val focus = remember { FocusRequester() }
    val window = LocalWindowInfo.current
    LaunchedEffect(Unit) {
        if (window.isWindowFocused) focus.requestFocus()
        done()
    }
    return focusRequester(focus)
}

/** Never leave stale matches actionable while a new query is running. Small queues are
 * synchronous so a hardware typing burst does not cause a spinner for every character.
 */
@Composable
private fun matchingRows(source: QueueRows, query: String): List<QueueRow>? {
    if (query.isEmpty()) return source.all
    if (source.all.size <= 256) return remember(source, query) { source.filter(query) }
    var rows by remember(source, query) { mutableStateOf<List<QueueRow>?>(null) }
    LaunchedEffect(source, query) {
        rows = withContext(Dispatchers.Default) { source.filter(query) { ensureActive() } }
    }
    return rows
}

/** Jump directly across long lists. Only neighboring rows animate, respecting reduced motion. */
private suspend fun LazyListState.jumpToRow(index: Int, center: Boolean, motion: Boolean) {
    val layout = layoutInfo
    val itemHeight = layout.visibleItemsInfo.firstOrNull { it.index == index }?.size
        ?: layout.visibleItemsInfo.firstOrNull()?.size ?: 0
    val offset = if (center) -((layout.viewportSize.height - itemHeight).coerceAtLeast(0) / 2) else 0
    if (motion && abs(firstVisibleItemIndex - index) in 1..12) animateScrollToItem(index, offset)
    else scrollToItem(index, offset)
}

/** Pair navigation on key-up. Field editing, modified shortcuts and unrelated keys pass through. */
@Composable
private fun Modifier.queueNavigation(enabled: Boolean, list: LazyListState, count: Int, jump: (Int) -> Unit): Modifier {
    var pressed by remember(enabled, list, count) { mutableIntStateOf(-1) }
    return onFocusChanged { if (!it.hasFocus) pressed = -1 }.onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (!enabled) return@onPreviewKeyEvent false
        val target = queueJump(event.keyCode, list.firstVisibleItemIndex,
            list.layoutInfo.visibleItemsInfo.size, count) ?: return@onPreviewKeyEvent false
        when (event.action) {
            android.view.KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) pressed = if (event.hasNoModifiers() && !event.isCanceled) event.keyCode else -1
                pressed == event.keyCode
            }
            android.view.KeyEvent.ACTION_UP -> {
                if (pressed != event.keyCode) return@onPreviewKeyEvent false
                pressed = -1
                if (!event.isCanceled && event.hasNoModifiers()) jump(target)
                true
            }
            else -> false
        }
    }
}
