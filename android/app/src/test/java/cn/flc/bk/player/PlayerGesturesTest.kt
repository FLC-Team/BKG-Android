package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlayerGesturesTest {
    @Test fun switchingScrubBandsDoesNotJumpAndFineMovementCanCommit() {
        val scrub = PrecisionScrub(200_000, 10f, 220f, 40f, 8f)
        val drag = PlayerDrag(8f)
        fun move(x: Float, lift: Float): Long {
            drag.move(x - 80f, -lift)
            return scrub.update(x, lift)
        }
        assertEquals(100_000, move(110f, 0f))
        assertEquals(100_000, move(110f, 40f))
        assertEquals(2, scrub.scale)
        assertFalse(scrub.canRelease(drag))
        assertEquals(110_000, move(130f, 40f))
        assertEquals(110_000, move(130f, 80f))
        assertEquals(4, scrub.scale)
        assertTrue(scrub.canRelease(drag))
        assertEquals(105_000, move(110f, 80f))
        assertEquals(105_000, move(110f, 120f))
        assertEquals(10, scrub.scale)
        assertEquals(107_000, move(130f, 117f))
        assertEquals(107_000, move(130f, 0f))
        assertEquals(1, scrub.scale)
        assertEquals(117_000, move(140f, 0f))
        assertEquals(200_000, move(500f, 0f))
        assertEquals(0, move(-10f, 0f))
    }

    @Test fun aDiagonalFinishOrVerticalQueueGestureCannotAccidentallySeek() {
        val scrub = PrecisionScrub(60_000, 0f, 240f, 40f, 8f)
        val drag = PlayerDrag(8f)
        drag.move(30f, 0f)
        scrub.update(150f, 0f)
        drag.move(31f, -72f)
        scrub.update(151f, 72f)
        assertFalse(scrub.canRelease(drag))
        scrub.update(155f, 72f)
        assertFalse(scrub.canRelease(drag))
        val queue = PlayerDrag(8f)
        queue.move(5f, -70f)
        scrub.update(195f, 72f)
        assertFalse(scrub.canRelease(queue))
        assertTrue(scrub.canRelease(drag))
        scrub.update(195f, 0f)
        scrub.update(195f, 72f)
        assertFalse(scrub.canRelease(drag))
    }

    @Test fun holdsAccelerateContinuouslyAndStayOnTheSameRecording() {
        fun time(ms: Long) = heldPosition(40_000, 1, 130_000, ms)
        assertEquals(42_000, time(0))
        assertEquals(48_000, time(1500))
        assertEquals(48_012, time(1501))
        assertEquals(78_000, time(4000))
        assertEquals(78_030, time(4001))
        assertEquals(129_999, time(10_000))
        assertEquals(32_000, heldPosition(40_000, -1, 130_000, 1500))
        assertEquals(0, heldPosition(40_000, -1, 130_000, 10_000))
    }

    @Test fun endNoticeOnlyAppearsDuringUninterruptedPlayback() {
        val song = Track("voice", "标题")
        val live = PlaybackState(listOf(song, Track("next", "后续")), 0, playing = true,
            playWhenReady = true, positionMs = 84_000, durationMs = 90_000)
        assertTrue(live.approachingEnd(false))
        assertFalse(live.approachingEnd(true))
        assertFalse(live.copy(positionMs = 83_999).approachingEnd(false))
        assertFalse(live.copy(positionMs = 90_000).approachingEnd(false))
        assertFalse(live.copy(pending = song).approachingEnd(false))
        assertFalse(live.copy(failed = song).approachingEnd(false))
        assertFalse(live.copy(interrupted = true).approachingEnd(false))
        assertFalse(live.copy(mode = PlayMode.SINGLE).approachingEnd(false))
        assertFalse(live.copy(playing = false).approachingEnd(false))
        assertFalse(live.copy(playWhenReady = false).approachingEnd(false))
    }
}
