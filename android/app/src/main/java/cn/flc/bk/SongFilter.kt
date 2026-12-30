package cn.flc.bk

import android.view.KeyEvent
import android.view.ViewTreeObserver
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.PlayerKey
import cn.flc.bk.player.QueueEscapeKeys
import cn.flc.bk.player.Track

/** Only an explicit open creates a return point. A filter inherited from an offline
 * directory is part of that visit, and must not be erased by system Back.
 */
internal data class SongSearchOrigin(val index: Int, val offset: Int, val query: String)

@Composable
internal fun SongBar(title: String, play: () -> Unit, canPlay: Boolean,
                     actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).songTopTitle().heightIn(min = 48.dp).wrapContentHeight()
            .padding(start = 16.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        IconButton(play, enabled = canPlay) { PageIcon(ActionIcons.play, "播放当前列表") }
        actions()
    }
}

/** Count visible occurrences, including unavailable rows. A partial page has no reliable final size. */
internal fun songFilterCount(found: Int, total: Int, filtered: Boolean, partial: Boolean): String {
    val scope = if (partial) "已加载" else "共"
    return if (filtered) "找到 $found 首 / $scope $total 首" else "$scope $total 首歌曲"
}

/** Selection owns its first Escape. Only a matched pair may clear the same text in this list.
 * The independent local-only chip, sort order and full playback source are left intact.
 */
internal class SongFilterEscape(private val input: SongListInput, private val query: String) {
    private val keys = QueueEscapeKeys()
    fun reset() = keys.reset()

    fun handle(
        code: Int, action: Int, device: Int, modified: Boolean, repeat: Int,
        cancelled: Boolean, focused: Boolean
    ): Boolean {
        if (!focused || query.isEmpty() || query != input.filter.value || input.selected.value.isNotEmpty()) {
            reset()
            return false
        }
        val result = keys.handle(code, action, device, modified, repeat, cancelled, focused)
        if (result == PlayerKey.Close) input.changeFilter("")
        return result != PlayerKey.Pass
    }
}

/** Bind below the selection toolbar and after the focused child, ahead of the activity's
 * drawer fallback. Empty music-library sections have their own unrelated search inputs.
 */
@Composable
internal fun FilteredSongTable(
    input: SongListInput, position: LazyListState, total: Int, navigation: SongListNavigation,
    selection: SongSelection, rows: List<Track>, hearts: SongFavorites?, localShelf: Boolean,
    current: () -> Boolean, toolbar: @Composable () -> Unit,
    content: LazyListScope.(Dp, Boolean, Boolean) -> Unit
) {
    val view = LocalView.current
    val query = input.filter.value
    val enabled = LocalSelectionBackEnabled.current && total > 0 && query.isNotEmpty() && input.selected.value.isEmpty()
    val escape = remember(input, query) { SongFilterEscape(input, query) }
    if (enabled) DisposableEffect(view, escape) {
        val observer = view.viewTreeObserver
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { if (!it) escape.reset() }
        observer.addOnWindowFocusChangeListener(listener)
        onDispose {
            escape.reset()
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
        }
    }
    Box(Modifier.fillMaxSize().onFocusChanged { if (!it.hasFocus) escape.reset() }
        .onKeyEvent { event ->
            val key = event.nativeKeyEvent
            enabled && escape.handle(key.keyCode, key.action, key.deviceId, !key.hasNoModifiers(),
                key.repeatCount, key.isCanceled, view.hasWindowFocus())
        }.focusGroup()) {
        SongGestureList(position, selection, rows, 2, hearts, localShelf, current, toolbar) {
            SongTable(position, total, navigation, content)
        }
    }
}

/** A hardware keyboard or dismissed IME leaves the editor focused. Count only a visible
 * editor: lazy lists can retain a focused item after it has scrolled out of the viewport.
 */
@Composable
internal fun Modifier.protectBrowserInput(): Modifier {
    val edits = LocalBrowserEdits.current ?: return this
    var focused by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    if (focused && visible) DisposableEffect(edits) {
        edits.begin()
        onDispose { edits.end() }
    }
    return onFocusChanged { focused = it.isFocused }
        .onGloballyPositioned { visible = it.isAttached && !it.boundsInWindow().isEmpty }
}

/** Reserve the trailing action independently of wrapping labels. Only this list owns
 * the filter. The app bar's search still navigates to the global catalog.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SongSearchActions(
    expanded: Boolean, button: FocusRequester, compact: Boolean, toggle: () -> Unit,
    content: @Composable FlowRowScope.(tight: Boolean) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tight = maxWidth < 330.dp
        FlowRow(Modifier.fillMaxWidth().padding(end = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp)) {
            content(tight)
        }
        IconButton(toggle, Modifier.align(Alignment.TopEnd).size(48.dp).focusRequester(button)) {
            if (expanded) PageIcon(Icons.Default.Clear, "关闭列表搜索")
            else PageIcon(Icons.Default.Search, "搜索当前列表")
        }
    }
}

@Composable
internal fun SongFilterField(
    input: SongListInput, found: Int, total: Int, partial: Boolean, pendingLocal: Boolean,
    editor: FocusRequester = remember(input) { FocusRequester() }, showEditor: Boolean = true
) {
    val text = input.filter.value
    val matched = input.matchedOnly.value
    val mode = LocalInputModeManager.current
    val view = LocalView.current
    var attached by remember(input) { mutableStateOf(true) }
    DisposableEffect(input) { onDispose { attached = false } }
    fun clear(all: Boolean) {
        if (!attached || text != input.filter.value || matched != input.matchedOnly.value) return
        // Both buttons may disappear on activation. Retain keyboard focus in the editor
        // without opening the soft keyboard for a touch user.
        if (showEditor && mode.inputMode == InputMode.Keyboard && view.hasWindowFocus()) editor.requestFocus()
        if (all) input.clearFilters() else input.changeFilter("")
    }
    if (showEditor) {
        val hint = if (partial) "筛选已加载的歌曲" else "筛选歌名、歌手、专辑"
        // Retain the IME's composing range locally. A clear from the list or its originating
        // directory replaces the draft without restoring a stale selection or composition.
        var draft by remember(input) { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
        val value = if (draft.text == text) draft else TextFieldValue(text, TextRange(text.length))
        SideEffect { if (draft != value) draft = value }
        OutlinedTextField(value, {
            draft = it
            input.changeFilter(it.text)
        }, Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(editor).protectBrowserInput()
            .semantics { contentDescription = hint }
            .onPreviewKeyEvent {
                val key = it.nativeKeyEvent
                draft.composition != null && key.keyCode == KeyEvent.KEYCODE_ESCAPE && key.hasNoModifiers()
            },
            placeholder = { Text(hint) }, singleLine = true,
            trailingIcon = { if (text.isNotEmpty()) IconButton({ clear(false) }) {
                PageIcon(Icons.Default.Clear, "清除筛选")
            } },
            shape = RoundedCornerShape(18.dp))
    }
    val filtered = text.isNotBlank() || matched
    Text(if (pendingLocal) "尚未取得本机匹配信息" else songFilterCount(found, total, filtered, partial),
        Modifier.padding(top = 4.dp, bottom = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (found == 0 && filtered && total > 0 && !pendingLocal) {
        Text("没有匹配的歌曲")
        TextButton({ clear(true) }, Modifier.heightIn(min = 48.dp)) { Text("清空全部筛选") }
    }
}
