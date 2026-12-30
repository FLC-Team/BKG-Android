package cn.flc.bk

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.QueueRows
import cn.flc.bk.player.Track
import cn.flc.bk.player.queueRecording
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

private fun PlaybackState.sameTurn(other: PlaybackState) =
    queueRevision == other.queueRevision && currentIndex == other.currentIndex &&
        playbackTurn == other.playbackTurn && mode == other.mode &&
        pending == null && other.pending == null

/** A restored service can rebuild equal lists. A new turn, proposed replacement or FIFO
 * edit invalidates both commands even if the selected row still occupies the same index.
 */
internal fun PlaybackState.sameSongQueue(live: PlaybackState): Boolean {
    if (!sameTurn(live) || queue != live.queue || upcoming != live.upcoming) return false
    if (upcoming === live.upcoming || upcoming.indices.all { upcoming[it] === live.upcoming[it] }) return true
    // Equal restored duplicates can exchange priority without changing List.equals().
    val before = QueueRows(queue).priorities(upcoming).rows
    return before.size == upcoming.size && before == QueueRows(live.queue).priorities(live.upcoming).rows
}

private const val AMBIGUOUS = -2

/** Match the player's recording identity across library sources. Prefer a unique playlist
 * occurrence, never the first of several rows with the same ID or recording.
 */
private fun List<Track>.target(song: Track, recording: String): Int {
    var match = -1
    var exact = -1
    forEachIndexed { index, track ->
        if (track.queueRecording != recording) return@forEachIndexed
        match = if (match == -1) index else AMBIGUOUS
        if (track.id == song.id) {
            if (exact >= 0) return AMBIGUOUS
            exact = index
        }
    }
    return if (exact >= 0) exact else match
}

/** Capture one popup's actions. Removing a row and withdrawing its priority turn are
 * distinct operations. A unique queued occurrence may exist even when removal is ambiguous.
 */
internal class SongQueueMenu(song: Track, val expected: PlaybackState, waiting: Boolean) {
    private val recording = song.queueRecording
    private val row = if (song.unavailable || song.id.isBlank()) -1 else expected.queue.target(song, recording)
    private val priority = if (row == -1) -1 else expected.upcoming.target(song, recording)
    private val ready = !waiting && expected.pending == null
    val removeAt = row.takeIf { ready && it >= 0 }
    val cancelTurn = expected.upcoming.getOrNull(priority)?.takeIf { ready }
    private val editable = removeAt != null || cancelTurn != null
    val hint = when {
        row == -1 -> null
        !ready -> "播放准备中，稍后可调整队列"
        row == AMBIGUOUS || priority == AMBIGUOUS -> "有多条同曲，请在播放队列中选择"
        else -> null
    }
    private var stale = false
    var closed = false
        private set

    /** Remember intervening edits even if the list is later restored. Progress emissions
     * reuse both lists and do not re-scan them or trigger Compose updates.
     */
    suspend fun watch(playback: StateFlow<PlaybackState>) {
        if (!editable) return
        playback.distinctUntilChanged { a, b ->
            a.queue === b.queue && a.upcoming === b.upcoming && a.sameTurn(b)
        }.first { !expected.sameSongQueue(it) }
        stale = true
    }

    fun close() { closed = true }

    /** Recheck the live state synchronously too. The flow collector can be a frame behind. */
    fun take(live: PlaybackState, current: Boolean, waiting: Boolean, edit: Boolean): Boolean {
        if (closed) return false
        close()
        return current && (!edit || (editable && !waiting && !stale && expected.sameSongQueue(live)))
    }
}

internal class SongQueueActions(val next: MenuAction, val remove: MenuAction?, val hint: MenuAction?)

/** Only the open sheet owns a queue lookup. The shortcut and removal share its snapshot. */
@Composable
internal fun rememberSongQueueActions(
    song: Track, dismiss: () -> Unit, current: () -> Boolean, enqueue: () -> Unit,
    playback: StateFlow<PlaybackState> = Playback.state, waiting: () -> Boolean = Playback::waitingForService,
    cancel: ((Track) -> Unit)? = null, remove: ((Int) -> Unit)? = null, unavailable: () -> Unit = {}
): SongQueueActions {
    val menu = remember(song, playback) { SongQueueMenu(song, playback.value, waiting()) }
    DisposableEffect(menu) { onDispose(menu::close) }
    LaunchedEffect(menu) { menu.watch(playback) }
    fun act(edit: Boolean, command: () -> Unit) {
        if (menu.closed) return
        val allowed = menu.take(playback.value, current(), waiting(), edit)
        dismiss()
        if (allowed) command() else unavailable()
    }
    val queued = menu.cancelTurn
    val next = if (queued == null) {
        MenuAction("下一首播放", MenuIcons.next) { act(false, enqueue) }
    } else {
        MenuAction("取消插播", MenuIcons.remove) { act(true) {
            if (cancel != null) cancel(queued) else Playback.cancelNext(queued, menu.expected)
        } }
    }
    val removal = menu.removeAt?.let { index ->
        MenuAction("从播放队列移除", MenuIcons.remove, destructive = true) { act(true) {
            if (remove != null) remove(index) else Playback.remove(index, menu.expected)
        } }
    }
    return SongQueueActions(next, removal, menu.hint?.let { MenuAction(it, SettingsIcons.about, enabled = false) {} })
}
