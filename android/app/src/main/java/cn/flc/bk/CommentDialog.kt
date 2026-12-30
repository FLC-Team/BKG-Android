package cn.flc.bk

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.isActive
import uniffi.bk_core.Comment

/** A floating window can report the full display height after a resize. Cap both lists
 * to the host's measured safe area before applying the dialog's own gutters and limits.
 */
@Composable
internal fun DiscussionSheet(back: () -> Unit, wide: Boolean = false, content: @Composable () -> Unit) {
    BoxWithConstraints {
        val limit = if (wide && maxWidth >= 840.dp) 1000.dp else 620.dp
        val viewport = Modifier.sizeIn(maxWidth = maxWidth, maxHeight = maxHeight)
        PaneDialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(viewport.padding(12.dp, 16.dp).widthIn(max = limit).heightIn(max = 800.dp).fillMaxSize(),
                shape = RoundedCornerShape(28.dp), content = content)
        }
    }
}

/** The dialog sits above the initiating screen. System back dismisses replies first.
 * Save list coordinates on disposal, without binding a View or Activity to the ViewModel.
 */
@Composable
internal fun CommentDialog(browser: CommentBrowser) {
    if (!browser.visible) return
    val kind = browser.kind ?: return
    val page = browser.feed
    val parent = page.parent
    val count = if (parent == null) browser.total else page.total
    val heading = if (parent == null) kind.label + "评论" else "评论回复"
    val categories = rememberLazyListState()
    val words = rememberLazyListState()
    // Two quick callbacks must not pop both the open thread and its parent window.
    val back = { if (browser.visible && browser.feed === page) browser.back() }
    DiscussionSheet(back, wide = kind == Kind.SONG) {
        Column(Modifier.padding(top = 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = if (parent == null) 22.dp else 6.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (parent != null) IconButton(back) {
                    PageIcon(Icons.AutoMirrored.Filled.ArrowBack, "返回评论")
                }
                Column(Modifier.weight(1f)) {
                    Text(heading + (count?.let { " · $it" } ?: ""), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    if (browser.title.isNotBlank()) Subtitle(browser.title)
                }
                Text("只读", Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                IconButton({ if (browser.visible && browser.feed === page) browser.close() }) {
                    PageIcon(Icons.Default.Close, "关闭评论")
                }
            }
            HorizontalDivider(Modifier.padding(top = 10.dp))
            CommentFeedList(browser, categories, words)
        }
    }
}

/** A dialog and the song tabs share filter, thread and scroll behaviour. */
@Composable
internal fun CommentFeedList(
    browser: CommentBrowser, categories: LazyListState, words: LazyListState,
    modifier: Modifier = Modifier, showSummary: Boolean = false
) {
    val selected = browser.feed
    val listing = browser.listing
    val comments = rememberCommentPosition(listing)
    val replies = if (listing !== selected) rememberCommentPosition(selected) else null
    BoxWithConstraints(modifier.fillMaxSize()) {
        val split = selected.thread != null && canSplitComments(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale)
        val destination = if (split) 2 else if (selected.thread == null) 0 else 1
        DestinationPage(destination, Modifier.fillMaxSize(), browser.visible) {
            Row(Modifier.fillMaxSize()) {
                // Key by the actual feed so a resize moves, rather than recreates, its scroll state.
                val columns = if (split) listOf(listing, selected) else listOf(selected)
                for (page in columns) key(page) {
                    val child = page.thread != null
                    if (child && split) VerticalDivider()
                    Box(Modifier.weight(if (child) 1f else 1.1f).fillMaxHeight()
                        .semantics { paneTitle = if (child) "评论回复" else "评论列表" }) {
                        CommentColumn(browser, page, if (child) checkNotNull(replies) else comments,
                            categories, words, showSummary)
                    }
                }
            }
        }
    }
}

/** Two readable columns need room for author, message and large type after insets. */
internal fun canSplitComments(width: Float, height: Float, fontScale: Float): Boolean {
    val scale = fontScale.coerceAtLeast(1f)
    return width >= 740f * scale && height >= 230f * scale
}

/** Keep both positions above the remeasured layout. A narrow window may temporarily
 * hide the listing, but it must not replace the reply state with the parent's cursor.
 */
@Composable
private fun rememberCommentPosition(page: CommentFeed): LazyListState {
    val position = remember(page) { LazyListState(page.index, page.offset) }
    DisposableEffect(position) {
        onDispose {
            if (position.layoutInfo.totalItemsCount > 0) {
                page.index = position.firstVisibleItemIndex
                page.offset = position.firstVisibleItemScrollOffset
            }
        }
    }
    return position
}

@Composable
private fun CommentColumn(
    browser: CommentBrowser, page: CommentFeed, position: LazyListState, categories: LazyListState,
    words: LazyListState, showSummary: Boolean
) {
    val parent = page.parent
    val scope = rememberCoroutineScope()
    val active = { scope.isActive && browser.visible }
    LazyColumn(Modifier.fillMaxSize(), position, contentPadding = PaddingValues(20.dp, 12.dp)) {
        if (showSummary) item("summary") {
            val count = if (parent == null) browser.total else page.total
            val label = if (parent == null) "评论" else "回复"
            Text(label + (count?.let { " · $it" } ?: "") + "   /   只读",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(bottom = 8.dp))
        }
        if (parent != null) item {
            Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Text("原评论  ·  " + parent.author, fontWeight = FontWeight.Medium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(parent.content.ifBlank { "暂无文字内容" }, Modifier.padding(top = 6.dp))
                }
            }
        } else if (browser.categories.isNotEmpty() || browser.words.isNotEmpty()) item {
            CommentFilters(browser, page, categories, words, active)
        }
        items(page.rows) { row ->
            val thread = browser.replyKey(row, page)
            val open = thread != null && browser.feed.thread == thread && browser.feed.parent == row
            CommentRow(row, open, if (thread == null) null else { {
                if (active()) browser.replies(row, page)
            } })
        }
        item { CommentFooter(page) { if (active()) browser.load(page) } }
    }
}

@Composable
private fun CommentFilters(
    browser: CommentBrowser, page: CommentFeed, categories: LazyListState, words: LazyListState, visible: () -> Boolean
) {
    fun select(filter: CommentFilter) {
        if (visible()) browser.select(filter, page)
    }
    val active = browser.filter
    val all = CommentFilter()
    LazyRow(state = categories, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            FilterChip(active == all, { select(all) }, { Text("全部评论") })
        }
        items(browser.categories, key = { it.id }) { option ->
            val choice = CommentFilter(category = option.id)
            FilterChip(active == choice, { select(choice) }, {
                Text(option.title, Modifier.widthIn(max = 190.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            })
        }
    }
    if (browser.words.isNotEmpty()) {
        Subtitle("大家在聊")
        LazyRow(state = words, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(browser.words, key = { it }) { word ->
                val choice = CommentFilter(word = word)
                FilterChip(active == choice, { select(if (active == choice) all else choice) }, {
                    Text("# $word", Modifier.widthIn(max = 210.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                })
            }
        }
    }
    if (active != all) page.total?.let { Subtitle("筛选结果 · $it 条") }
}

@Composable
private fun CommentRow(row: Comment, open: Boolean, onReplies: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(36.dp).background(if (open) colors.primary else colors.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center) {
            val initial = remember(row.author) { row.author.take(Character.charCount(row.author.codePointAt(0))) }
            Text(initial, color = if (open) colors.onPrimary else colors.onPrimaryContainer, fontWeight = FontWeight.Medium)
        }
        Column(Modifier.weight(1f)) {
            Text(row.author, fontWeight = FontWeight.Medium, fontSize = 15.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (row.time.isNotBlank()) Subtitle(row.time)
            Text(row.content.ifBlank { "暂无文字内容" }, Modifier.padding(top = 6.dp), lineHeight = 24.sp)
            if (onReplies != null) TextButton(onReplies, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text(if (open) "收起回复" else if (row.replyCount > 0) "查看 " + row.replyCount + " 条回复" else "查看回复")
            }
        }
    }
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = .55f))
}

@Composable
private fun CommentFooter(page: CommentFeed, load: () -> Unit) {
    val label = if (page.parent == null) "评论" else "回复"
    Column(Modifier.fillMaxWidth().padding(vertical = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val error = page.error
        when {
            page.loading && page.rows.isEmpty() -> LoadingRows("正在加载$label", comments = true)
            page.loading -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在加载$label…", Modifier.padding(top = 14.dp))
            }
            error != null -> {
                Text(error, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(load) { Text("重试") }
            }
            page.rows.isEmpty() -> Text("暂无$label", color = MaterialTheme.colorScheme.onSurfaceVariant)
            page.more -> OutlinedButton(load) { Text("加载更多$label") }
            else -> Subtitle("已读完 · 共 " + page.rows.size + " 条")
        }
    }
}
