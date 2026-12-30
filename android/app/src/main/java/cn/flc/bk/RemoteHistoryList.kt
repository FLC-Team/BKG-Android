package cn.flc.bk

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.StateFlow

/** A history row is an event, not a unique recording. Keep its position as the lazy
 * key within one successful refresh. Use original tracks for playback and playlist edits.
 */
@Composable
internal fun RemoteHistoryList(
    model: BrowseModel, history: PersonalPages<Track>, position: LazyListState, likes: List<Track>,
    find: (String) -> Unit, playback: StateFlow<PlaybackState> = Playback.state,
    header: @Composable () -> Unit
) {
    val window = history.window
    val result = remember(window) { Results(window.rows, page = window.page, total = window.rows.size) }
    val liked = remember(likes) { likes.mapTo(hashSetOf()) { it.recordingId } }
    key(window.firstPage) {
        val current = currentCatalogRow(window.rows, playback)
        fun rowKey(index: Int) = "played:$index"
        val target = remember(position, current) {
            SongListNavigation(current, if (current >= 0) rowKey(current) else null)
        }
        CatalogSongFrame(model, result, enabled = true, position = position, firstSong = 2,
            barTitle = "云端最近播放", headerFocus = target.header, isCurrent = {
                model.libraryPage == 7 && history.window === window
            }) { actions ->
            SongTable(position, window.rows.size, target) { _, _, _ ->
                item {
                    Column(Modifier.songJumpAnchor(target.header).focusable()) {
                        header()
                        Section("LISTENING HISTORY", "云端最近播放", "刷新") { history.load() }
                    }
                }
                // SongTable expects two header slots before the first occurrence.
                item { if (actions != null) CatalogSongToolbar(actions) }
                itemsIndexed(window.rows, key = { index, _ -> rowKey(index) }) { index, song ->
                    Box(if (index == current) Modifier.songJumpAnchor(target.current) else Modifier) {
                        CatalogSongRow(song, model, song.recordingId in liked, find, index, window.rows.size,
                            current, actions = actions)
                    }
                }
                item { PersonalFooter(history, "还没有云端收听记录") }
            }
        }
    }
}
