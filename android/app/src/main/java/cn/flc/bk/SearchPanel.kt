package cn.flc.bk

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch

/** Keep the IME's selection and composing range intact. Keyboard suggestions are navigated
 * without moving focus away from the field or intercepting candidate selection.
 */
@Composable
internal fun SearchPanel(model: BrowseModel, back: () -> Unit, positions: List<SearchPosition>,
                         results: @Composable () -> Unit) {
    val search = model.searchUi
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    var retryHistory by remember(model) { mutableIntStateOf(0) }
    var historyError by remember(model, retryHistory) { mutableStateOf(false) }
    val history by remember(model, retryHistory) {
        model.history.catch {
            if (it is CancellationException) throw it
            historyError = true
            emit(emptyList())
        }
    }.collectAsStateWithLifecycle(emptyList())
    var clear by rememberSaveable(model.owner) { mutableStateOf(false) }
    val blank = search.draft.text.isBlank()
    val choices = when {
        search.composing || search.pendingComposition || search.showingResults || search.tooLong -> emptyList()
        blank -> history + search.trending.options.filterNot(history::contains)
        else -> search.displayedHints
    }
    var cursor by remember(search.draft.text, choices) { mutableIntStateOf(-1) }
    val suggestions = rememberSaveable(search.draft.text, saver = LazyListState.Saver) { LazyListState() }
    LaunchedEffect(search) {
        if (search.draft.text.isEmpty() && model.sheet == null) focus.requestFocus()
    }
    LaunchedEffect(cursor) {
        if (cursor in choices.indices) suggestions.scrollToItem(cursor)
    }

    fun submit(word: String? = null) {
        if (search.composing) return
        if (word != null && search.draft.text.isNotBlank() && word !in search.displayedHints) return
        val submitted = model.submitSearch(search, word, positions.map { it.capture() })
        if (submitted) manager.clearFocus()
    }

    Column(Modifier.fillMaxSize().padding(16.dp, 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) { PageIcon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
            OutlinedTextField(
                value = search.draft, onValueChange = search::edit, singleLine = true,
                modifier = Modifier.weight(1f).focusRequester(focus).protectBrowserInput()
                    .semantics { contentDescription = "搜索歌曲、歌手、专辑、歌单或歌词" }
                    .searchEnter(search, choices.getOrNull(cursor), ::submit)
                    .onPreviewKeyEvent { key ->
                        if (search.composing || key.type != KeyEventType.KeyDown ||
                            key.isCtrlPressed || key.isMetaPressed || key.isAltPressed) return@onPreviewKeyEvent false
                        when {
                            choices.isNotEmpty() && key.key in listOf(Key.DirectionDown, Key.DirectionUp) -> {
                                val step = if (key.key == Key.DirectionDown) 1 else -1
                                cursor = if (cursor < 0 && step < 0) choices.lastIndex
                                    else (cursor + step + choices.size) % choices.size
                                true
                            }
                            key.key == Key.Escape -> { cursor = -1; manager.clearFocus(); true }
                            else -> false
                        }
                    },
                shape = RoundedCornerShape(26.dp),
                placeholder = {
                    Text(search.defaultWord.ifBlank { "搜索歌曲、歌手、专辑" },
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                isError = search.tooLong,
                trailingIcon = {
                    if (search.draft.text.isNotEmpty()) IconButton({
                        search.edit(TextFieldValue())
                        focus.requestFocus()
                    }) { PageIcon(Icons.Default.Clear, "清空搜索") }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit(choices.getOrNull(cursor)) })
            )
            SearchAction(search) { submit() }
        }
        Spacer(Modifier.height(10.dp))
        Tabs(searchKinds.map { it.label }, searchKinds.indexOf(search.kind)) { search.select(searchKinds[it]) }
        when {
            search.showingResults -> {
                if (search.refreshRequest && search.result.error != null && search.result.count > 0) {
                    SearchRefreshError(search::load)
                }
                DestinationPage(searchKinds.indexOf(search.kind), Modifier.fillMaxWidth().weight(1f), true, results)
            }
            search.tooLong -> Text("搜索词最多 256 个字符", color = MaterialTheme.colorScheme.error)
            search.composing -> Spacer(Modifier.fillMaxWidth())
            search.pendingComposition -> Subtitle("输入已保留，可继续编辑或直接搜索")
            else -> RevealColumn(state = suggestions, contentPadding = PaddingValues(bottom = 18.dp)) {
                val recent = if (blank) history.size else 0
                itemsIndexed(choices) { index, word ->
                    if (index == 0 && recent > 0) Section("HISTORY", "最近搜索", "清空历史") { clear = true }
                    if (index == recent) {
                        if (blank) Section("TRENDING", "大家都在搜")
                        else Section("SUGGESTIONS", "搜索建议")
                    }
                    val remove: (() -> Unit)? = if (index < recent) ({ model.forgetSearch(word) }) else null
                    SearchOption(word, index - recent + 1, index == cursor, remove) { submit(word) }
                }
                item {
                    if (blank && historyError) TextButton({ retryHistory++ }) { Text("读取历史失败，重试") }
                    val hints = if (blank) search.trending else search.hints
                    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        when {
                            hints.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            hints.failed -> TextButton({ search.updateHints(retry = true) }) {
                                Text(if (blank) "热搜暂时不可用，重试" else "建议暂时不可用，重试")
                            }
                            choices.isEmpty() -> Subtitle(if (blank) "输入关键词开始搜索" else "暂无建议，可直接搜索")
                        }
                        if (blank && search.fallback.failed) TextButton(search::retryDefault) {
                            Text("默认搜索词暂时不可用，重试")
                        }
                    }
                }
            }
        }
    }
    if (clear) PaneAlertDialog(
        onDismissRequest = { clear = false },
        scrollBody = true, warning = true,
        title = { Text("清空搜索历史？") },
        text = { Text(if (model.signedIn) "仅删除这台设备上当前账号的搜索记录。" else "仅删除这台设备上的访客搜索记录。") },
        confirmButton = { TextButton({ clear = false; model.clearHistory() }) { Text("清空") } },
        dismissButton = { TextButton({ clear = false }) { Text("取消") } }
    )
}

@Composable
internal fun SearchRefreshError(retry: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("刷新失败，仍显示上次结果", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error)
        TextButton(retry) { Text("重试刷新") }
    }
}

/** A committed query already has a result tab. Refresh that tab without adding to history
 * or discarding its last successful page. Editing the text restores normal submission.
 */
@Composable
internal fun SearchAction(search: SearchSession, modifier: Modifier = Modifier, submit: () -> Unit) {
    val manager = LocalFocusManager.current
    if (search.showingResults) key(search.submitted, search.kind) {
        val result = search.result
        IconButton({
            manager.clearFocus()
            search.refresh()
        }, modifier, enabled = !result.loading) {
            if (result.loading && search.refreshRequest) {
                CircularProgressIndicator(Modifier.size(PageGlyph), strokeWidth = 2.dp)
            } else PageIcon(Icons.Default.Refresh, "刷新${search.kind.label}搜索结果")
        }
    } else IconButton(submit, modifier, enabled = search.canSubmit) {
        PageSearchIcon()
    }
}

private data class EnterPress(val code: Int, val text: String, val choice: String?)

/** Clearing focus on key-down can send the matching key-up to the toolbar's back button.
 * Keep both halves in the field. Soft-IME Search still goes through KeyboardActions.
 */
@Composable
internal fun Modifier.searchEnter(search: SearchSession, selected: String?, submit: (String?) -> Unit): Modifier {
    var pending by remember(search) { mutableStateOf<EnterPress?>(null) }
    return onFocusChanged { if (!it.hasFocus) pending = null }.onPreviewKeyEvent { key ->
        val event = key.nativeKeyEvent
        val code = event.keyCode
        if (code != android.view.KeyEvent.KEYCODE_ENTER && code != android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)
            return@onPreviewKeyEvent false
        val eligible = !search.composing && !event.isCanceled &&
            !key.isCtrlPressed && !key.isMetaPressed && !key.isAltPressed
        when (key.type) {
            KeyEventType.KeyDown -> {
                if (event.repeatCount == 0)
                    pending = if (eligible) EnterPress(code, search.draft.text, selected) else null
                pending?.code == code
            }
            KeyEventType.KeyUp -> {
                val down = pending ?: return@onPreviewKeyEvent false
                if (down.code != code) return@onPreviewKeyEvent false
                pending = null
                if (eligible && down.text == search.draft.text && down.choice == selected) submit(down.choice)
                true
            }
            else -> false
        }
    }
}

@Composable
private fun SearchOption(word: String, rank: Int, highlighted: Boolean, remove: (() -> Unit)?, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .background(if (highlighted) colors.primaryContainer else colors.surface.copy(alpha = 0f))
        .clickable(onClick = choose).heightIn(min = 50.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (remove == null) Text(rank.toString().padStart(2, '0'), Modifier.width(38.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (rank <= 3) colors.primary else colors.onSurfaceVariant)
        else PageIcon(ActionIcons.history, null, Modifier.padding(end = 14.dp), tint = colors.onSurfaceVariant)
        Text(word, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (remove == null) PageIcon(ActionIcons.open, null, tint = colors.primary)
        else IconButton(remove) { PageIcon(Icons.Default.Clear, "移除搜索记录 $word") }
    }
}
