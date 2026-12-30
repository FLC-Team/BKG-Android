package cn.flc.bk.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.*
import org.junit.Test

class AutomaticNavigationTest {
    private val tracks = (1..8).map { Track("kg::$it:", "测试 $it", audioId = it.toString()) }
    private val votes = ShuffleVotes()
    private val intent = PlaybackIntent().apply { request(true) }

    private fun start(queue: PlayQueue) = PlaybackService.Request(
        checkNotNull(queue.navigate(1, auto = true)), automatic = true, signal = .8,
        navigation = NavigationAttempts(queue.current?.navigationKey)
    )

    /** The active decoder uses the latest confirmed cursor, not the old proposal. */
    private fun PlaybackService.Request.active(queue: PlayQueue = choice.confirm()) =
        PlaybackService.Request(checkNotNull(queue.at(queue.index)), resume = true, navigation = confirmedNavigation)

    @Test fun missingResourcesAreDistinctFromAccessErrorsAndBackoff() {
        for (status in listOf(404, 410)) {
            assertTrue(missingMedia(status, setOf(null, "Content-Type")))
            for (header in listOf("rEtRy-AfTeR", "SSA-Code", "WWW-authenticate", "Proxy-Authenticate")) {
                assertFalse(missingMedia(status, setOf(header)))
            }
        }
        for (status in listOf(0, 400, 401, 403, 408, 416, 429, 451, 500, 502, 503, 504)) {
            assertFalse(missingMedia(status, emptySet()))
        }
        assertTrue(trackPlaybackFailure(tracks[0], PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED))
        assertTrue(trackPlaybackFailure(tracks[0], PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED))
        assertFalse(trackPlaybackFailure(tracks[0], PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
    }

    @Test fun lateDecoderFailureDoesNotReplayThePredecessorOrRetryTheRejectedSource() {
        val queue = PlayQueue(tracks.take(3) + tracks[1], 0)
        val first = start(queue)
        val repaired = first.active().copy(onlineOnly = true, recovered = true)
        assertSame(first.navigation, repaired.confirmedNavigation)
        val next = checkNotNull(repaired.afterTrackFailure(votes, intent))
        assertEquals(tracks[2], next.choice.track)
        assertTrue(next.automatic)
        assertFalse(next.resume || next.recovered || next.onlineOnly)
        assertNull(next.signal)
        assertSame(first.navigation, next.navigation)
        assertNull(next.active().afterTrackFailure(votes, intent))
        assertNull(start(PlayQueue(tracks.take(2), 0)).active().afterTrackFailure(votes, intent))
    }

    @Test fun restrictionBeforeReadyKeepsAnExplicitReplayButCannotCreateOne() {
        for (mode in listOf(PlayMode.LOOP, PlayMode.SHUFFLE)) {
            val queue = PlayQueue(tracks.take(3), 0, priority = listOf(1, 0, 2)).withMode(mode)
            val original = start(queue)
            val next = checkNotNull(original.afterTrackFailure(votes, intent))
            assertEquals(0, next.choice.index)
            assertEquals(listOf(1, 0, 2), queue.priority)
            assertEquals(listOf(2), next.choice.confirm().priority)
            val last = checkNotNull(next.afterTrackFailure(votes, intent))
            assertEquals(2, last.choice.index)
            assertNull(last.afterTrackFailure(votes, intent))
            val noReplay = PlayQueue(tracks.take(2), 0, priority = listOf(1)).withMode(mode)
            assertNull(start(noReplay).afterTrackFailure(votes, intent))
            val manual = start(queue).copy(automatic = false)
            assertEquals(2, manual.afterTrackFailure(votes, intent)?.choice?.index)
        }
    }

    @Test fun lateFailureHonorsARequeuedPredecessorAndCommitsOnlyItsTurn() {
        for (mode in listOf(PlayMode.LOOP, PlayMode.SHUFFLE)) {
            val queue = PlayQueue(tracks.take(4), 0, priority = listOf(1)).withMode(mode)
            val first = start(queue)
            val live = first.choice.confirm().enqueue(tracks[0]).enqueue(tracks[3])
            assertEquals(tracks[1], live.current)
            val replay = checkNotNull(first.active(live).afterTrackFailure(votes, intent))
            assertEquals(tracks[0], replay.choice.track)
            assertEquals(listOf(0, 3), live.priority)
            val confirmed = replay.choice.confirm()
            assertEquals(tracks[0], confirmed.current)
            assertEquals(listOf(3), confirmed.priority)
            if (mode == PlayMode.SHUFFLE) assertEquals(listOf(0, 1, 0), confirmed.history)
        }
    }

    @Test fun priorityCannotReviveThePredecessorAfterItTooFailed() {
        val first = start(PlayQueue(tracks.take(4), 0))
        val live = first.choice.confirm().enqueue(tracks[0]).enqueue(tracks[3])
        val replay = checkNotNull(first.active(live).afterTrackFailure(votes, intent))
        val next = checkNotNull(replay.afterTrackFailure(votes, intent))
        assertEquals(tracks[3], next.choice.track)
        val requeued = next.choice.confirm().enqueue(tracks[0])
        val fallback = checkNotNull(next.active(requeued).afterTrackFailure(votes, intent))
        assertEquals(tracks[2], fallback.choice.track)
    }

    @Test fun rejectedCandidatesBeforeAndAfterReadyShareTheSameFiveSourceLimit() {
        val queue = PlayQueue(tracks, 0)
        var request = start(queue)
        for (index in 1..5) {
            assertEquals(index, request.choice.index)
            val failing = if (index % 2 == 0) request else request.active()
            val next = failing.afterTrackFailure(votes, intent)
            if (index == 5) assertNull(next) else request = checkNotNull(next)
        }
        assertEquals(2, start(queue).afterTrackFailure(votes, intent)?.choice?.index)
    }

    @Test fun confirmedFailureUsesEditedPriorityAndDoesNotConsumeTwoShuffleTurns() {
        val queue = PlayQueue(tracks, 0, priority = listOf(3, 5)).withMode(PlayMode.SHUFFLE)
        val first = start(queue)
        val live = first.choice.confirm().cancelNext(tracks[5]).enqueue(tracks[7])
        val replacement = checkNotNull(first.active(live).afterTrackFailure(votes, intent))
        assertEquals(listOf(7), live.priority)
        assertEquals(listOf(0, 3), live.history)
        assertEquals(7, replacement.choice.index)
        val committed = replacement.choice.confirm()
        assertTrue(committed.priority.isEmpty())
        assertEquals(listOf(0, 3, 7), committed.history)
        assertNull(votes.snapshot())
    }

    @Test fun explicitActionsSingleRepeatAndPendingHeadsetPauseCannotAdvance() {
        val first = start(PlayQueue(tracks, 0))
        assertNull(first.copy(automatic = false).confirmedNavigation)
        assertNull(first.copy(navigation = null).active().afterTrackFailure(votes, intent))
        assertNull(first.active().copy(navigation = null).afterTrackFailure(votes, intent))
        assertNull(first.active().copy(choice = first.active().choice.copy(localOnly = true))
            .afterTrackFailure(votes, intent))
        assertNull(first.active(first.choice.confirm().withMode(PlayMode.SINGLE)).afterTrackFailure(votes, intent))
        intent.press(3)
        assertNull(first.afterTrackFailure(votes, intent))
        assertNull(first.active().afterTrackFailure(votes, intent))
        intent.cancelTap()
        intent.interrupt()
        assertNull(first.active().afterTrackFailure(votes, intent))
        intent.request(false)
        assertNull(first.afterTrackFailure(votes, intent))
        intent.request(true)
        assertEquals(2, first.active().afterTrackFailure(votes, intent)?.choice?.index)
    }
}
