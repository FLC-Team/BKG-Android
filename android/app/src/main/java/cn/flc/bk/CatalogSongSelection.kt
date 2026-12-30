package cn.flc.bk

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.Track

/** A catalogue can legitimately repeat a recording. Only the selection widget sees
 * occurrence keys. Playback, links and playlist operations always get the original rows.
 * An append keeps the original objects as its prefix. A replacement first page, even
 * one with equal IDs, must not inherit selections or an old toolbar's callbacks.
 */
internal class CatalogSongRows(
    val tracks: List<Track>, val page: Int, previous: CatalogSongRows? = null
) {
    val input: SongListInput = if (previous != null && page > previous.page && tracks.size >= previous.tracks.size &&
        previous.tracks.indices.all { tracks[it] === previous.tracks[it] }) previous.input
        else SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
    private val repeated = mutableMapOf<String, Track>()
    val slots = run {
        val seen = hashSetOf<String>()
        tracks.mapIndexed { index, song ->
            if (song.unavailable || song.id.isBlank() || !song.id.startsWith("catalog-row:") && seen.add(song.id)) song
            else {
                val key = "catalog-row:$index"
                repeated[key] = song
                Track(key, "")
            }
        }
    }
    val loaded = tracks.filter { !it.unavailable && it.id.isNotBlank() }

    fun originals(selected: List<Track>) =
        if (repeated.isEmpty()) selected else selected.map { repeated[it.id] ?: it }
}

/** Ignore callbacks retained across changes of page, query or selection. Only explicit
 * actions use the exact ordered snapshot shown on screen, never a subsequent page.
 */
internal class CatalogSongActions(
    private val rows: CatalogSongRows,
    private val selection: SongSelection,
    signedIn: Boolean,
    private val isCurrent: () -> Boolean,
    private val play: (Track) -> Unit,
    private val dispatch: (SongBatchAction, List<Track>) -> Unit
) {
    val count = rows.loaded.size
    val selecting = selection.ids.isNotEmpty()
    private val chosen = rows.originals(selection.songs)
    val allowAdd = signedIn && selecting && chosen.all { it.libraryHash != null }

    private fun current() = selection.current && isCurrent()
    fun canOpenLink() = !selecting && current()
    fun selected(index: Int) = rows.slots[index].id in selection.ids
    fun selectable(index: Int) = rows.slots[index].id in selection.visible.ids

    fun toggle(index: Int) {
        if (current()) selection.toggle(rows.slots[index].id)
    }

    fun click(index: Int) {
        if (!current() || !selectable(index)) return
        if (selecting) selection.toggle(rows.slots[index].id) else play(rows.tracks[index])
    }

    fun all() {
        if (current()) selection.all()
    }

    fun playLoaded() {
        if (current() && !selecting && count > 0) dispatch(SongBatchAction.Play, rows.loaded)
    }

    fun batch(action: SongBatchAction) {
        if (!current() || chosen.isEmpty()) return
        when (action) {
            SongBatchAction.Play, SongBatchAction.Next -> {
                dispatch(action, chosen)
                selection.clear()
            }
            SongBatchAction.Add -> if (allowAdd) dispatch(action, chosen)
            SongBatchAction.Remove -> Unit
        }
    }
}

private class CatalogSongWindow {
    var committed: CatalogSongRows? = null
}

/** Mount inside the page/query key. The batch bar stays pinned while the ordinary
 * play/select buttons scroll with the grid or search results on a short display.
 */
@Composable
internal fun CatalogSongFrame(
    model: BrowseModel, result: Results, enabled: Boolean, isCurrent: () -> Boolean,
    favoriteSource: SongFavorites? = null, position: LazyListState? = null,
    firstSong: Int = 1, barTitle: String? = null, headerFocus: FocusRequester? = null,
    content: @Composable (CatalogSongActions?) -> Unit
) {
    if (!enabled) {
        content(null)
        return
    }
    val window = remember(model) { CatalogSongWindow() }
    val rows = window.committed?.takeIf { it.tracks === result.tracks && it.page == result.page }
        ?: CatalogSongRows(result.tracks, result.page, window.committed)
    SideEffect { window.committed = rows }
    val selection = rememberSongSelection(rows.input, rows.slots, rows.slots)
    val actions = remember(model, rows, selection, isCurrent) {
        CatalogSongActions(rows, selection, model.signedIn, isCurrent, model::play) { action, chosen ->
            when (action) {
                SongBatchAction.Play -> model.playAll(chosen)
                SongBatchAction.Next -> model.playNext(chosen)
                SongBatchAction.Add -> if (model.session != null && Account.client === model.session &&
                    Catalog.active.value?.login?.client === model.session) model.prompt = PlaylistPrompt.Choose(chosen)
                SongBatchAction.Remove -> Unit
            }
        }
    }
    BackHandler(actions.selecting && LocalSelectionBackEnabled.current) { selection.clear() }
    // Share the membership index across all visible occurrences, including repeated recordings.
    val favorites = favoriteSource ?: if (rows.loaded.isNotEmpty()) rememberSongFavorites(model) else null
    SongSelectionFrame(selection, filtered = false, allowAdd = actions.allowAdd, allowRemove = false,
        act = actions::batch, top = if (position != null && barTitle != null)
            rememberSongTop(position, headerFocus) else null) {
        CompositionLocalProvider(LocalCatalogFavorites provides favorites) {
            if (position == null) content(actions.takeIf { rows.tracks.isNotEmpty() })
            else {
                val toolbar: (@Composable () -> Unit)? = if (barTitle == null) null else {
                    { SongBar(barTitle, actions::playLoaded, actions.count > 0) }
                }
                SongGestureList(position, selection, rows.slots, firstSong, favorites, false, isCurrent, toolbar) {
                    content(actions.takeIf { rows.tracks.isNotEmpty() })
                }
            }
        }
    }
}

@Composable
internal fun CatalogSongToolbar(actions: CatalogSongActions) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically) {
        if (actions.selecting) {
            Subtitle("点击歌曲可更改选择")
        } else {
            Button(actions::playLoaded, enabled = actions.count > 0,
                contentPadding = PaddingValues(horizontal = 12.dp)) {
                PageIcon(ActionIcons.play, null, Modifier.padding(end = 4.dp))
                Text("播放已加载 ${actions.count} 首")
            }
            Spacer(Modifier.width(6.dp))
            TextButton(actions::all, enabled = actions.count > 0) { Text("全选已加载") }
        }
    }
}
