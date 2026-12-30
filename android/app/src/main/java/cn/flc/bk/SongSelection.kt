package cn.flc.bk

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.Track

/** A playlist occurrence, including its file ID, is the unit of selection. Never expand an
 * ambiguous ID to two rows or let a filtered-out duplicate turn it into a valid selection.
 */
internal class SelectableSongs(
    source: List<Track>, private val rows: List<Track>, val ambiguous: Set<String> = duplicates(source)
) {
    companion object {
        fun duplicates(source: List<Track>): Set<String> = buildSet {
            val seen = HashSet<String>()
            for (song in source) if (!seen.add(song.id)) add(song.id)
        }
    }
    val ids: Set<String> = buildSet {
        for (song in rows) if (!song.unavailable && song.id.isNotBlank() && song.id !in ambiguous) add(song.id)
    }

    fun chosen(selection: Set<String>): List<Track> = if (selection.isEmpty()) emptyList()
        else rows.filter { it.id in selection && it.id in ids }
}

/** Capture precisely the order and items shown by the toolbar. Late presses cannot apply an
 * older selection after a filter edit, clear, or new selection in another pane.
 */
internal class SongSelection(private val input: SongListInput, val visible: SelectableSongs) {
    private val before = input.selected.value
    private val filter = input.filter.value
    private var retired = false
    val songs = visible.chosen(before)
    // Visible IDs are unique and a subset of the captured selection. Avoid comparing/rebuilding
    // thousands of IDs on every playback tick when nothing was filtered out.
    val ids: Set<String> = if (songs.size == before.size) before else songs.mapTo(linkedSetOf()) { it.id }
    val current get() = !retired && input.filter.value == filter &&
        (input.selected.value == before || input.selected.value == ids)

    fun retire() { retired = true }

    fun prune() {
        if (before !== ids && current) input.selected.value = ids
    }

    fun toggle(id: String) {
        if (!current || id !in visible.ids) return
        input.selected.value = if (id in ids) ids - id else ids + id
    }

    fun all() { if (current) input.selected.value = visible.ids }

    /** The preview never changes the source. A cancelled drag or stale page leaves it intact. */
    fun applyRange(range: SongSelectionRange) {
        if (current && range.before === ids) input.selected.value = range.result()
    }

    fun clear() { if (current) input.selected.value = emptySet() }
}

/** Set or clear the interval according to the first row. Reversing past a row restores
 * its original value, including holes, without toggling it for every pointer event.
 */
internal class SongSelectionRange(
    val before: Set<String>, private val rows: List<Track>, private val eligible: Set<String>,
    private val start: Int
) {
    private val add = rows[start].id !in before
    var end by mutableIntStateOf(start)
        private set

    fun extend(index: Int): Boolean {
        if (index !in rows.indices || index == end) return false
        end = index
        return true
    }

    fun checked(index: Int): Boolean {
        val id = rows[index].id
        return if (id in eligible && index in minOf(start, end)..maxOf(start, end)) add else id in before
    }

    fun result(): Set<String> = before.toMutableSet().apply {
        for (index in minOf(start, end)..maxOf(start, end)) {
            val id = rows[index].id
            if (id in eligible) {
                if (this@SongSelectionRange.add) add(id) else remove(id)
            }
        }
    }
}

@Composable
internal fun rememberSongSelection(
    input: SongListInput, tracks: List<Track>, rows: List<Track>
): SongSelection {
    val ambiguous = remember(tracks) { SelectableSongs.duplicates(tracks) }
    val eligible = remember(tracks, rows) { SelectableSongs(tracks, rows, ambiguous) }
    val selection = remember(input, eligible, input.filter.value, input.selected.value) {
        SongSelection(input, eligible)
    }
    DisposableEffect(selection) { onDispose { selection.retire() } }
    val edits = LocalBrowserEdits.current
    if (edits != null && selection.ids.isNotEmpty()) DisposableEffect(edits) {
        edits.begin()
        onDispose { edits.end() }
    }
    SideEffect { selection.prune() }
    return selection
}

internal enum class SongBatchAction(val title: String) {
    Play("播放"), Next("插播"), Add("添加到歌单"), Remove("移除")
}

/** Keep selection actions reachable after a long scroll. On narrow panes only secondary
 * commands move to the menu. The selection count, close and play controls remain visible.
 */
@Composable
internal fun SongSelectionFrame(
    selection: SongSelection,
    filtered: Boolean,
    allowAdd: Boolean,
    allowRemove: Boolean,
    act: (SongBatchAction) -> Unit,
    returnFocus: (() -> Unit)? = null,
    top: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val keys = rememberSongSelectionKeys(selection)
    val input = LocalInputModeManager.current
    val view = LocalView.current
    var toolbarFocused by remember { mutableStateOf(false) }
    val cancel: () -> Unit = {
        if (selection.current) {
            if (toolbarFocused && input.inputMode == InputMode.Keyboard && view.hasWindowFocus()) returnFocus?.invoke()
            selection.clear()
        }
    }
    Column(Modifier.fillMaxSize().songSelectionInput(keys, selection, cancel)) {
        if (selection.songs.isNotEmpty()) {
            val count = selection.songs.size
            val chooseAll = count < selection.visible.ids.size
            val actions = buildList {
                add(SongBatchAction.Next)
                if (allowAdd) add(SongBatchAction.Add)
                if (allowRemove) add(SongBatchAction.Remove)
            }
            Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                    val wide = maxWidth >= 590.dp * scale
                    val compact = maxWidth < 192.dp + 84.dp * scale
                    val allLabel = if (filtered) "全选筛选结果" else "全选"
                    Row(Modifier.fillMaxWidth().onFocusChanged { toolbarFocused = it.hasFocus }.focusGroup(),
                        verticalAlignment = Alignment.CenterVertically) {
                        IconButton(cancel) { PageIcon(Icons.Default.Close, "取消选择") }
                        Text(if (compact) "$count" else "已选 $count 首", Modifier.weight(1f).songTopTitle(top).semantics {
                            liveRegion = LiveRegionMode.Polite
                            if (compact) contentDescription = "已选 $count 首"
                        },
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleSmall)
                        if (chooseAll && !compact) {
                            if (wide) TextButton(selection::all) { Text(allLabel) }
                            else IconButton(selection::all) { PageIcon(Icons.Default.Check, allLabel) }
                        }
                        IconButton({ act(SongBatchAction.Play) }) { PageIcon(ActionIcons.play, "播放已选 $count 首") }
                        if (wide) {
                            actions.forEach { action -> TextButton({ act(action) }) { Text(action.title) } }
                        } else {
                            Box {
                                var menu by remember(selection, actions) { mutableStateOf(false) }
                                IconButton({ menu = true }) { PageIcon(Icons.Default.MoreVert, "更多多选操作") }
                                if (menu) ActionSheet("已选 $count 首", { menu = false }) {
                                    MenuGrid(buildList {
                                        if (chooseAll && compact) add(MenuAction(allLabel, MenuIcons.multi) {
                                            menu = false
                                            selection.all()
                                        })
                                        for (action in actions) {
                                            val icon = when (action) {
                                                SongBatchAction.Next -> MenuIcons.next
                                                SongBatchAction.Add -> MenuIcons.addPlaylist
                                                SongBatchAction.Remove -> MenuIcons.remove
                                                SongBatchAction.Play -> SettingsIcons.play
                                            }
                                            add(MenuAction(action.title, icon,
                                                destructive = action == SongBatchAction.Remove) {
                                                menu = false
                                                if (selection.current) act(action)
                                            })
                                        }
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
        CompositionLocalProvider(LocalSongSelectionKeys provides keys, LocalSongTop provides top) {
            Box(Modifier.fillMaxWidth().weight(1f), content = content)
        }
    }
}
