package cn.flc.bk.player

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

/** Consecutive commands before a decoder confirms. All rows and identifiers are synthetic. */
class RapidNavigationTest {
    private val songs = List(9) { Track("test-$it", "样本 $it") }
    private val initial = PlayQueue(songs, 0)

    @Test fun playTargetsTheSelectionUntilItIsConfirmedOrWithdrawn() {
        val pick = PlaybackService.Request(checkNotNull(initial.at(1)), manualSelection = true)
        val skip = PlaybackService.Request(checkNotNull(initial.navigate(1)), navigation = NavigationAttempts(),
            manualSelection = true)
        assertTrue(pick.ownsPlayCommand)
        assertTrue(skip.ownsPlayCommand)
        assertTrue(skip.copy(navigation = null, manualSelection = false).ownsPlayCommand)
        assertTrue(pick.copy(manualSelection = false, onlineOnly = true).ownsPlayCommand)
        assertTrue(PlaybackService.Request(pick.choice.copy(localOnly = true)).ownsPlayCommand)
        assertFalse(skip.copy(automatic = true, manualSelection = false).ownsPlayCommand)
        val current = PlaybackService.Request(checkNotNull(initial.at(0)), resume = true)
        assertFalse(current.copy(onlineOnly = true).ownsPlayCommand)
        assertFalse(current.copy(reopening = true).ownsPlayCommand)
        assertFalse(PlaybackService.Request(current.choice, replayAt = 0L).ownsPlayCommand)
    }

    @Test fun leavingThePriorityPrefixDoesNotRestartItOnTheNextTap() {
        for (mode in listOf(PlayMode.LOOP, PlayMode.SINGLE)) {
            val queue = initial.withMode(mode).enqueueAll(listOf(songs[3], songs[4]))
            var moving: Choice? = null
            val observed = List(5) {
                moving = queue.navigate(1, pending = moving)!!
                moving!!.index
            }
            assertEquals(listOf(3, 4, 5, 6, 7), observed)
            assertEquals(listOf(3, 4), queue.priority)
            assertEquals(0, queue.index)
            val accepted = moving!!.confirm()
            assertTrue(accepted.priority.isEmpty())
            assertEquals(7, accepted.index)
            assertEquals(8, accepted.navigate(1)!!.index)
        }
    }

    @Test fun cancellingAnEarlierTurnNeverConsumesANewInsertion() {
        val queue = initial.enqueueAll(songs.subList(3, 6))
        val first = queue.navigate(1)!!
        val second = queue.navigate(1, pending = first)!!
        val removed = queue.cancelNext(songs[3])
        val shifted = second.afterEdit(removed)
        assertEquals(1, shifted.priorityCount)
        val edited = removed.enqueue(songs[3])
        val revised = shifted.afterEdit(edited)
        assertEquals(listOf(5, 3), revised.confirm().priority)
        val third = edited.navigate(1, pending = revised)!!
        assertEquals(5, third.index)
        assertEquals(3, edited.navigate(1, pending = third)!!.index)
    }

    @Test fun directSelectionCanOnlyFulfilTheInsertionItOriginallySaw() {
        val queue = initial.enqueueAll(listOf(songs[2], songs[5], songs[7]))
        val requested = queue.select(songs[5])
        assertEquals(listOf(2, 7), requested.confirm().priority)
        val afterCancel = queue.cancelNext(songs[5])
        val replacement = afterCancel.enqueue(songs[5])
        val late = requested.afterEdit(afterCancel).afterEdit(replacement)
        assertEquals(listOf(2, 7, 5), late.confirm().priority)
        val addedDuringLoad = initial.at(5)!!.afterEdit(initial.enqueue(songs[5]))
        assertEquals(listOf(5), addedDuringLoad.confirm().priority)
        assertEquals(5, queue.navigate(1, pending = queue.at(2))!!.index)
        assertEquals(2, queue.navigate(1, pending = requested)!!.index)
    }

    @Test fun aRemovedCurrentRowCanFulfilTheHeadOnlyOnceIncludingWraparound() {
        for (mode in listOf(PlayMode.LOOP, PlayMode.SINGLE)) {
            for (live in listOf(0, songs.lastIndex)) {
                val successor = (live + 1) % songs.size
                val queue = initial.copy(index = live).withMode(mode)
                    .enqueueAll(listOf(songs[successor], songs[4]))
                val proposal = queue.replacement(ShuffleVotes())!!
                assertEquals(listOf(successor, 4), queue.priority)
                val kept = proposal.confirm()
                assertEquals(songs[successor], kept.current)
                assertEquals(songs[4], kept.navigate(1)!!.track)
            }
        }
        // A different row with the same recording remains an intentional later turn.
        val duplicate = PlayQueue(listOf(songs[0], songs[1], songs[1]), 0, priority = listOf(2))
        assertEquals(listOf(1), duplicate.replacement(ShuffleVotes())!!.confirm().priority)
    }

    @Test fun leavingRealHistoryDoesNotJumpBackIntoItWhileSkippingUnconfirmedDraws() {
        val queue = PlayQueue(songs.take(5), 0, PlayMode.SHUFFLE, history = listOf(0, 1, 2),
            cursor = 0, remaining = setOf(3, 4))
        for (seed in 0..20) {
            val rng = Random(seed)
            val a = queue.navigate(1, random = rng)!!
            val b = queue.navigate(1, pending = a, random = rng)!!
            val c = queue.navigate(1, pending = b, random = rng)!!
            val d = queue.navigate(1, pending = c, random = rng)!!
            assertEquals(listOf(1, 2), listOf(a.index, b.index))
            assertEquals(setOf(3, 4), setOf(c.index, d.index))
            val accepted = d.confirm()
            assertEquals(listOf(0, d.index), accepted.history)
            assertEquals(setOf(c.index), accepted.remaining)
            assertEquals(accepted, QueueSnapshot.decode(QueueSnapshot(accepted).encode()).order)
        }
    }

    @Test fun anotherTapAtRoundEndCanBypassTheLastPendingDrawWithoutMarkingItHeard() {
        val queue = PlayQueue(songs.take(4), 0, PlayMode.SHUFFLE, history = listOf(1, 2, 0),
            cursor = 2, remaining = setOf(3))
        val last = queue.navigate(1)!!
        assertEquals(3, last.index)
        val next = queue.navigate(1, pending = last)!!
        assertTrue(next.newRound)
        assertTrue(next.index in 1..2)
        assertEquals(setOf(3), queue.remaining)
        val accepted = next.confirm()
        assertTrue(3 in accepted.remaining)
        assertFalse(3 in accepted.history)
        assertEquals(listOf(1, 2, 0, next.index), accepted.history)
    }

    @Test fun repeatedShufflePressesWrapWithoutCommittingIntermediateRows() {
        val queue = PlayQueue(songs.take(2), 0).withMode(PlayMode.SHUFFLE)
        for (direction in listOf(1, -1)) {
            val votes = ShuffleVotes()
            // A released preload may still own the first draw.
            var pending: Choice? = if (direction > 0) votes.reserve(queue) else queue.navigate(direction)
            repeat(12) { tap ->
                val next = queue.navigate(direction, pending = pending, votes = votes)!!
                assertEquals(tap % 2, next.index)
                assertTrue(next.skipped.size <= 1)
                pending = next
            }
            assertEquals(0, queue.index)
            assertEquals(setOf(1), queue.remaining)
            assertEquals(listOf(0), queue.history)
            assertNull(votes.snapshot())
            val confirmed = pending!!.confirm()
            assertTrue(confirmed.remaining.isEmpty())
            assertEquals(if (direction > 0) listOf(0, 1) else listOf(1, 0), confirmed.history)
            assertEquals(1, confirmed.history[confirmed.cursor])
            assertEquals(confirmed, QueueSnapshot.decode(QueueSnapshot(confirmed).encode()).order)
        }
    }

    @Test fun wrappingSkipsKeepsThePriorityPrefixAndReturnsToRealHistory() {
        val queue = PlayQueue(songs.take(3), 0, PlayMode.SHUFFLE, priority = listOf(2),
            history = listOf(0, 1), cursor = 0, remaining = setOf(2))
        val priority = queue.navigate(1)!!
        val history = queue.navigate(1, pending = priority)!!
        val current = queue.navigate(1, pending = history)!!
        assertEquals(listOf(2, 1, 0), listOf(priority.index, history.index, current.index))
        val wrapped = queue.navigate(1, pending = current)!!
        assertEquals(1, wrapped.historyIndex)
        assertEquals(1, wrapped.priorityCount)
        assertEquals(listOf(2), queue.priority)
        val accepted = wrapped.confirm()
        assertTrue(accepted.priority.isEmpty())
        assertEquals(queue.history, accepted.history)
        assertEquals(queue.remaining, accepted.remaining)
        assertEquals(1, accepted.cursor)
    }

    @Test fun aFailedCandidateDoesNotReopenManuallyBypassedRowsOrItsOwnRecording() {
        val queue = PlayQueue(listOf(songs[0], songs[1], songs[2], songs[2]), 0)
            .withMode(PlayMode.SHUFFLE).enqueueAll(listOf(songs[1], songs[0], songs[2]))
        val first = queue.navigate(1)!!
        val replay = queue.navigate(1, pending = first)!!
        val sibling = queue.navigate(1, pending = replay)!!
        val failed = queue.navigate(1, pending = sibling)!!
        assertEquals(listOf(1, 0, 2, 3), listOf(first.index, replay.index, sibling.index, failed.index))
        assertNull(NavigationAttempts().next(failed, ShuffleVotes(), trackFailure = true,
            wantsPlay = true, interrupted = false, automatic = false))
        assertEquals(listOf(1, 0, 2), queue.priority)
        assertEquals(setOf(1, 2, 3), queue.remaining)
        assertEquals(listOf(0), queue.history)
    }

    @Test fun reversingReturnsToTheLiveOccurrenceOnlyAndPreservesPendingPriority() {
        val queue = PlayQueue(songs, 1, PlayMode.SHUFFLE, priority = listOf(6),
            history = listOf(0, 1), cursor = 1, remaining = (2..8).toSet())
        val back = queue.navigate(-1)!!
        val cancelled = queue.navigate(1, pending = back)!!
        assertTrue(cancelled.reversesNavigation(queue, back, 1))
        assertEquals(queue, cancelled.confirm())
        val forward = initial.navigate(1)!!
        val original = initial.navigate(-1, pending = forward)!!
        assertTrue(original.reversesNavigation(initial, forward, -1))
        assertFalse(original.reversesNavigation(initial.copy(), forward, -1))
        assertFalse(original.reversesNavigation(initial, forward, 1))
        assertFalse(original.copy(direct = true).reversesNavigation(initial, forward, -1))
        assertFalse(original.copy(priorityCount = 1).reversesNavigation(initial, forward, -1))
        val dupes = PlayQueue(listOf(songs[0], songs[1], songs[0]), 0)
        val selection = dupes.navigate(1)!!
        assertFalse(Choice(dupes, 2).reversesNavigation(dupes, selection, -1))
    }
}
