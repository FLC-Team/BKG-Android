package cn.flc.bk

import cn.flc.bk.player.PlayMode
import cn.flc.bk.player.PlayQueue
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SongQueueMenuTest {
    private val recording = Track("kg:abc:1:7", "同名")
    private val first = recording.copy(fileId = "11").asPlaylistRow()
    private val second = recording.copy(fileId = "22").asPlaylistRow()
    private val other = Track("kg:abc:1:8", "同名")
    private val state = PlaybackState(
        listOf(other, first, second), 0, upcoming = listOf(second), playbackTurn = 14
    )

    @Test fun recordingAliasCanWithdrawTheUniqueTurnButCannotGuessTheRowToRemove() {
        val menu = SongQueueMenu(recording, state, false)
        assertNull(menu.removeAt)
        assertNotNull(menu.hint)
        assertSame(second, menu.cancelTurn)
        val order = PlayQueue(state.queue, 0, priority = listOf(2))
        assertEquals(order.copy(priority = emptyList()), order.cancelNext(checkNotNull(menu.cancelTurn)))
        val unique = SongQueueMenu(recording.copy(id = "kg:ABC:1:7"),
            state.copy(queue = listOf(second, other)), false)
        assertEquals(0, unique.removeAt)
        assertSame(second, unique.cancelTurn)
        assertNull(unique.hint)
    }

    @Test fun exactOccurrenceWinsInBothListsButRestoredDuplicatesNeverPickAnArbitraryRow() {
        val legacy = state.copy(upcoming = listOf(first, second))
        val exact = SongQueueMenu(second.copy(), legacy, false)
        assertSame(second, exact.cancelTurn)
        assertEquals(2, exact.removeAt)
        val order = PlayQueue(legacy.queue, 0, priority = listOf(1, 2))
        assertEquals(listOf(1), order.cancelNext(checkNotNull(exact.cancelTurn)).priority)
        assertEquals(listOf(other, first), order.remove(checkNotNull(exact.removeAt)).tracks)
        val repeated = second.copy()
        val twice = state.copy(queue = listOf(other, second, repeated), upcoming = listOf(second, repeated))
        listOf(SongQueueMenu(recording, legacy, false), SongQueueMenu(second, twice, false)).forEach {
            assertNull(it.removeAt)
            assertNull(it.cancelTurn)
            assertNotNull(it.hint)
        }
        val one = twice.copy(upcoming = listOf(second))
        val switched = twice.copy(upcoming = listOf(repeated))
        assertEquals(one, switched)
        assertFalse(one.sameSongQueue(switched))
    }

    @Test fun sourceAndAlbumMustMatchAndBlockedRowsHaveNoActions() {
        val local = recording.copy(uri = "content://sample/item")
        val cloud = recording.copy(id = "cloud:sample:1", cloudAudioId = "1")
        val blocked = Track("restricted:sample:12", "占位")
        val existing = state.copy(queue = listOf(local, cloud, other, blocked), upcoming = listOf(local))
        listOf(recording, first, blocked, cloud.copy(id = "cloud:other:1")).forEach {
            val menu = SongQueueMenu(it, existing, false)
            assertNull(menu.removeAt)
            assertNull(menu.cancelTurn)
            assertNull(menu.hint)
        }
        assertSame(local, SongQueueMenu(local, existing, false).cancelTurn)
        assertEquals(1, SongQueueMenu(cloud, existing, false).removeAt)
        assertEquals(2, SongQueueMenu(other, existing, false).removeAt)
    }

    @Test fun preparationHidesDestructiveActionsButKeepsEnqueueAndNeverCarriesItAcrossAccounts() {
        for (waiting in listOf(false, true)) {
            val open = if (waiting) state else state.copy(pending = second)
            val menu = SongQueueMenu(second, open, waiting)
            assertNull(menu.cancelTurn)
            assertNull(menu.removeAt)
            assertNotNull(menu.hint)
            assertTrue(menu.take(open, current = true, waiting = waiting, edit = false))
            assertFalse(SongQueueMenu(second, open, waiting).take(state, true, false, true))
            assertFalse(SongQueueMenu(second, open, waiting).take(open, false, waiting, false))
        }
    }

    @Test fun liveGuardRejectsEditsAfterSessionStartupTurnPriorityOrPendingChanges() {
        for (live in listOf(
            state.copy(queue = listOf(other, second, first)),
            state.copy(queue = state.queue + recording),
            state.copy(currentIndex = 2), state.copy(playbackTurn = state.playbackTurn + 1),
            state.copy(upcoming = listOf(first)), state.copy(upcoming = emptyList()),
            state.copy(pending = first), state.copy(mode = PlayMode.SHUFFLE)
        )) {
            assertFalse(state.sameSongQueue(live))
            assertFalse(SongQueueMenu(second, state, false).take(live, true, false, true))
        }
        assertFalse(SongQueueMenu(second, state, false).take(state, false, false, true))
        assertFalse(SongQueueMenu(second, state, false).take(state, true, true, true))
        val disposed = SongQueueMenu(second, state, false)
        disposed.close()
        assertFalse(disposed.take(state, true, false, true))
    }

    @Test fun serviceRestoreAndProgressAllowOneClickButAnObservedEditRemainsStale() = runBlocking {
        val rebuilt = state.queue.map { it.copy() }
        val live = state.copy(queue = rebuilt, upcoming = listOf(rebuilt[2]), positionMs = 1_000, playing = true)
        assertTrue(state.sameSongQueue(live))
        assertFalse(state.sameSongQueue(live.copy(queueRevision = state.queueRevision + 2)))
        val once = SongQueueMenu(second, state, false)
        assertTrue(once.take(live, true, false, true))
        assertFalse(once.take(live, true, false, true))
        val playback = MutableStateFlow(state)
        val menu = SongQueueMenu(second, state, false)
        val watch = launch(start = CoroutineStart.UNDISPATCHED) { menu.watch(playback) }
        playback.value = live
        playback.value = live.copy(upcoming = emptyList())
        withTimeout(2_000) { watch.join() }
        playback.value = state
        assertFalse(menu.take(playback.value, true, false, true))
    }
}
