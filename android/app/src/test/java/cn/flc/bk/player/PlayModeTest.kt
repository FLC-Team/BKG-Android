package cn.flc.bk.player

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class PlayModeTest {
    private val songs = List(5) { Track("track-$it", "合成曲目 #$it", hash = it.toString()) }
    private val live = PlayQueue(songs, 0)

    @Test fun directChoicesAndCycleHaveTheSameModesAndLeaveTheSongInPlace() {
        assertEquals(PlayMode.SINGLE, PlayMode.LOOP.cycled())
        assertEquals(PlayMode.SHUFFLE, PlayMode.SINGLE.cycled())
        assertEquals(PlayMode.LOOP, PlayMode.SHUFFLE.cycled())
        for (from in PlayMode.entries) {
            val before = live.enqueue(songs[3]).withMode(from)
            for (to in PlayMode.entries) {
                val queue = before.withMode(to)
                assertEquals(to, queue.mode)
                if (from == to) assertSame(before, queue)
                assertSame(before.tracks, queue.tracks)
                assertEquals(0, queue.index)
                assertEquals(listOf(3), queue.priority)
                assertEquals(3, queue.navigate(1)!!.index)
                assertEquals(if (to == PlayMode.SINGLE) 0 else 3, queue.navigate(1, auto = true)!!.index)
            }
        }
    }

    @Test fun reselectingShuffleKeepsTheReservationCursorAndUnheardPool() {
        val heard = live.withMode(PlayMode.SHUFFLE).at(2)!!.confirm().at(3)!!.confirm()
        val back = heard.navigate(-1)!!.confirm()
        val votes = ShuffleVotes()
        val reserved = checkNotNull(votes.reserve(back, Random(42)))
        val unchanged = back.withMode(PlayMode.SHUFFLE)
        assertSame(back, unchanged)
        assertSame(reserved, votes.reserve(unchanged))
        assertEquals(heard, reserved.confirm())
        assertEquals(setOf(1, 4), unchanged.remaining)
        val saved = QueueSnapshot(unchanged.enqueue(songs[1]), 17_000L)
        val restored = QueueSnapshot.decode(saved.encode()).order
        assertEquals(saved.order, restored.withMode(PlayMode.SHUFFLE))
        assertEquals(listOf(1), restored.priority)
        assertEquals(listOf(0, 2, 3), restored.history)
        assertEquals(1, restored.cursor)
    }

    @Test fun changingModeTwiceRebasesTheUnconfirmedDrawInsteadOfReopeningTheOldRound() {
        val full = (1..4).fold(live.withMode(PlayMode.SHUFFLE)) { queue, row -> queue.at(row)!!.confirm() }
        assertTrue(full.remaining.isEmpty())
        val first = full.navigate(1, random = Random(13))!!
        val pending = full.navigate(1, pending = first, random = Random(14))!!
        assertTrue(pending.newRound)
        assertEquals(setOf(first.index), pending.skipped)
        val single = pending.afterEdit(full.withMode(PlayMode.SINGLE))
        val back = single.afterEdit(single.base.withMode(PlayMode.SHUFFLE))
        assertSame(pending.track, back.track)
        assertFalse(back.newRound)
        assertTrue(back.skipped.isEmpty())
        assertEquals(songs.indices.toSet() - full.index - pending.index, back.confirm().remaining)
        assertEquals(listOf(full.index, pending.index), back.confirm().history)
        val previous = full.navigate(-1)!!
        assertNotNull(previous.historyIndex)
        assertNull(previous.afterEdit(full.withMode(PlayMode.LOOP)).historyIndex)
    }

    @Test fun acceptedPriorityCandidateOnlySpendsItsPrefixOnConfirmation() {
        val queue = live.enqueueAll(listOf(songs[4], songs[2], songs[1]))
        val second = queue.navigate(1, pending = queue.navigate(1))!!
        val edited = second.afterEdit(queue.withMode(PlayMode.SHUFFLE))
        assertEquals(2, edited.priorityCount)
        assertEquals(listOf(4, 2, 1), edited.base.priority)
        assertEquals(0, edited.base.index)
        val confirmed = edited.confirm()
        assertEquals(2, confirmed.index)
        assertEquals(listOf(1), confirmed.priority)
        assertEquals(setOf(1, 3, 4), confirmed.remaining)
        assertEquals(listOf(0, 2), confirmed.history)
    }
}
