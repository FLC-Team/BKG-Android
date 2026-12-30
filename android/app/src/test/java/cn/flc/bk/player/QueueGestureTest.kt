package cn.flc.bk.player

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QueueGestureTest {
    private val songs = List(6) { Track("row-$it", "曲目 $it") }
    private val base = PlayQueue(songs, index = 1)

    @Test fun playlistMoveKeepsDecoderAndIndependentPriorityOccurrences() {
        val original = base.enqueue(songs[4]).enqueue(songs[0]).copy(localOnly = true)
        val moved = original.move(1, 4, false)
        assertSame(original.current, moved.current)
        assertTrue(moved.localOnly)
        assertEquals(4, moved.index)
        assertEquals(listOf(3, 0), moved.priority)
        assertEquals(original, moved.move(4, 1, false))
        assertSame(original, original.move(-1, 0, false))
        assertSame(original, original.move(1, 2, true))
        val swapped = original.move(1, 0, true)
        assertSame(original.tracks, swapped.tracks)
        assertSame(original.current, swapped.current)
        assertEquals(listOf(0, 4), swapped.priority)
        assertEquals(original, swapped.edited(QueueEdit.Undo(original, null)))
    }

    @Test fun identicalTrackInstancesKeepTheirExactMovedPriority() {
        val shared = songs.first()
        val order = PlayQueue(listOf(shared, songs[1], shared), 1).enqueue(shared).move(0, 2, false)
        val screen = QueueSnapshot(order).asPaused()
        val visible = QueueRows(screen.queue).priorities(screen.upcoming, screen.priorityRows)
        assertEquals(2, visible.rows.single().index)
        assertEquals(0, order.index)
        assertSame(shared, order.navigate(1)!!.track)
    }

    @Test fun shuffleMoveMapsEveryCursorAndNeverDrawsForDisplay() {
        val order = base.withMode(PlayMode.SHUFFLE).at(4)!!.confirm().at(3)!!.confirm()
            .navigate(-1)!!.confirm()
        val moved = order.move(4, 0, false)
        assertEquals(order.cursor, moved.cursor)
        assertEquals(order.history.map(order.tracks::get), moved.history.map(moved.tracks::get))
        assertEquals(order.remaining.map(order.tracks::get), moved.remaining.map(moved.tracks::get))
        assertEquals(moved.index, moved.history[moved.cursor])
        assertEquals(moved, QueueSnapshot.decode(QueueSnapshot(moved).encode()).order)
        val paused = QueueSnapshot(moved).asPaused()
        assertSame(songs[3], previewNeighbour(paused, 1))
        assertSame(songs[1], previewNeighbour(paused, -1))
        val shuffled = QueueSnapshot(base.withMode(PlayMode.SHUFFLE)).asPaused()
        assertNull(previewNeighbour(shuffled, 1))
        assertNull(previewNeighbour(shuffled, -1))
        assertNull(previewNeighbour(shuffled.copy(nextRow = 3, pending = songs[2]), 1))
        assertSame(songs[3], previewNeighbour(shuffled.copy(nextRow = 3), 1))
    }

    @Test fun pausedShufflePreviewsAreTheServiceChoicesEvenWithoutPreloading() {
        val order = base.withMode(PlayMode.SHUFFLE)
        val saved = QueueSnapshot(order)
        val encoded = saved.encode()
        val plan = checkNotNull(saved.planShuffle())
        val paused = saved.asPaused(plan)
        assertFalse(paused.playWhenReady || paused.playing || paused.sessionActive)
        assertNull(paused.pending)
        assertNotEquals(order.index, paused.nextRow)
        assertNotEquals(order.index, paused.previousRow)
        assertSame(plan.next.track, previewNeighbour(paused, 1))
        assertSame(plan.previous.track, previewNeighbour(paused, -1))
        val service = ShuffleVotes().apply { restore(saved.votes, plan) }
        repeat(12) {
            assertSame(plan, service.plan(order))
            assertSame(plan.next, service.reserve(order))
            assertSame(plan.previous, service.plan(order)?.previous)
        }
        assertEquals(encoded, saved.encode())
        assertEquals(listOf(order.index), order.history)
        assertEquals(songs.indices.toSet() - order.index, order.remaining)
        val committed = plan.next.confirm()
        assertEquals(paused.nextRow, committed.index)
        assertEquals(order.index, service.plan(committed)?.previous?.index)
        assertEquals(order.remaining - committed.index, committed.remaining)
        assertEquals(order.index, plan.previous.confirm().navigate(1)!!.index)
    }

    @Test fun shufflePlanRespectsQueueIdentityPriorityHistoryAndRoundBoundaries() {
        val votes = ShuffleVotes()
        val order = base.withMode(PlayMode.SHUFFLE).copy(remaining = emptySet())
        val plan = checkNotNull(votes.plan(order))
        assertTrue(plan.next.newRound)
        assertEquals(songs.indices.toSet() - plan.next.index, plan.next.confirm().remaining)
        val moved = order.move(0, 4, false)
        assertNull(QueueSnapshot(moved).asPaused(plan).nextRow)
        assertSame(moved, votes.reserve(moved)?.base)
        val forward = plan.next.confirm()
        val back = checkNotNull(votes.plan(forward)).previous.confirm()
        val redo = checkNotNull(votes.plan(back))
        assertEquals(forward.index, redo.next.index)
        assertEquals(forward.cursor, redo.next.historyIndex)
        val insert = songs.indices.first { it != back.index && it != forward.index }
        val priority = back.enqueue(songs[insert])
        val next = checkNotNull(votes.plan(priority)).next
        assertEquals(insert, next.index)
        assertSame(next, votes.reserve(priority))
        assertEquals(listOf(insert), priority.priority)
        assertTrue(next.confirm().priority.isEmpty())
        assertNull(votes.plan(PlayQueue(mode = PlayMode.SHUFFLE)))
        assertNull(votes.plan(base))
    }

    @Test fun priorityTurnsReturnToOriginalOrderAcrossEditsAndRestoration() {
        val queue = base.enqueue(songs[5]).enqueue(songs[4])
        val first = queue.navigate(1)!!.confirm()
        val second = first.navigate(1, auto = true)!!.confirm()
        assertEquals(songs[5], first.current)
        assertEquals(songs[4], second.current)
        assertSame(songs[2], second.navigate(1)!!.track)
        assertEquals(songs[2], previewNeighbour(QueueSnapshot(second).asPaused(), 1))
        assertEquals(second, QueueSnapshot.decode(QueueSnapshot(second).encode()).order)
        assertSame(songs[2], second.move(2, 0, false).remove(1).navigate(1)!!.track)
        assertSame(songs[3], second.remove(2).navigate(1)!!.track)
        assertNull(second.navigate(1)!!.confirm().resumeAt)
        assertNull(second.withMode(PlayMode.SHUFFLE).resumeAt)
        assertNull(second.at(0)!!.confirm().resumeAt)
        val legacy = JSONObject(QueueSnapshot(second).encode()).apply { remove("resumeAt") }
        assertNull(QueueSnapshot.decode(legacy.toString()).order.resumeAt)
        val pending = queue.navigate(1)!!
        val next = queue.navigate(1, pending = pending)!!
        assertSame(songs[2], next.confirm().navigate(1)!!.track)
        assertSame(songs[5], queue.navigate(1, pending = next)!!.track)
    }

    @Test fun contiguousPrioritiesDoNotRepeatTheSongJustPlayed() {
        val first = base.enqueue(songs[2]).enqueue(songs[3]).navigate(1)!!.confirm()
        val second = first.navigate(1)!!.confirm()
        assertSame(songs[4], second.navigate(1)!!.track)
        val last = PlayQueue(songs, 5).enqueue(Track("new", "新歌")).navigate(1)!!.confirm()
        assertSame(songs[0], last.navigate(1)!!.track)
    }

    @Test fun swipeNeverBootstrapsAnEmptyQueueAndUndoNeverChangesCurrentSong() {
        val empty = PlayQueue()
        val insert = QueueEdit.Insert(songs[3])
        assertSame(empty, empty.edited(insert))
        val queued = base.edited(insert)
        assertEquals(listOf(3), queued.priority)
        assertSame(queued, queued.edited(insert))
        assertSame(queued, queued.edited(QueueEdit.Remove(1)))
        assertEquals(base, queued.edited(QueueEdit.ClearPriorities))
        assertEquals(base, queued.edited(QueueEdit.Withdraw(songs[3])))
        val edited = queued.edited(QueueEdit.Remove(0))
        assertSame(queued.current, edited.current)
        assertEquals(queued, edited.edited(QueueEdit.Undo(queued, null)))
        assertSame(edited, edited.edited(QueueEdit.Undo(queued.copy(index = 3), null)))
    }

    @Test fun deferredRemovalIsInvalidatedByPlaybackOrQueueChanges() {
        val frame = QueueSnapshot(base).asPaused().copy(playbackTurn = 42, queueRevision = 9, playWhenReady = true)
        val message = QueueMessage("", frame, null, deferred = true, until = 5000)
        assertTrue(message.canFinish(frame.copy(positionMs = 200)))
        assertFalse(message.canFinish(frame.copy(playWhenReady = false)))
        assertFalse(message.canFinish(frame.copy(interrupted = true)))
        assertFalse(message.canFinish(frame.copy(seekRevision = 1)))
        assertFalse(message.canFinish(frame.copy(playbackTurn = 43)))
        assertFalse(message.canFinish(frame.copy(pending = songs[3])))
        assertFalse(message.canFinish(frame.copy(queueRevision = 10)))
    }

    @Test fun headersSeparateReorderGroupsAndReversalCancelsRemoval() {
        assertNull(queueRange(0, 5, 3))
        assertEquals(1..3, queueRange(2, 5, 3))
        assertNull(queueRange(4, 5, 3))
        assertEquals(5..7, queueRange(7, 5, 3))
        assertEquals(0..2, queueRange(0, 0, 3))
        assertNull(queueRange(3, 0, 3))
        assertTrue(queueSwipeArmed(-100f, 12f, 90f))
        assertFalse(queueSwipeArmed(-40f, 12f, 90f))
        assertFalse(queueSwipeArmed(-100f, 90f, 90f))
        assertFalse(queueSwipeArmed(100f, 0f, 90f))
    }
}
