package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackClockTest {
    @Test fun aLyricFrameCannotBorrowTheClockOfAnotherSeekOrListen() {
        val reader = LyricClock(11L, 4L)
        assertTrue(reader.accepts(11L, 4L))
        assertFalse(reader.accepts(11L, 5L))
        assertFalse(reader.accepts(12L, 4L))
        assertFalse(LyricClock(0L, 0L).accepts(0L, 0L))
    }

    @Test fun onlyTheConfirmedPlayingSourceCanSupplyWordFrames() {
        val song = Track("a", "甲")
        val state = PlaybackState(listOf(song), 0, playing = true, playWhenReady = true,
            sessionActive = true, playbackTurn = 5)
        assertTrue(state.canSampleWords())
        assertTrue(state.copy(changingQuality = true, pending = song).canSampleWords())
        assertTrue(state.copy(pending = Track("b", "乙")).canSampleWords())
        assertFalse(state.copy(playing = false).canSampleWords())
        assertFalse(state.copy(playWhenReady = false).canSampleWords())
        assertFalse(state.copy(interrupted = true).canSampleWords())
        assertFalse(state.copy(lowPower = true).canSampleWords())
        assertFalse(state.copy(sessionActive = false).canSampleWords())
        assertFalse(state.copy(playbackTurn = 0).canSampleWords())
    }

    @Test fun independentReadersReleaseWithoutStealingAReplacementWindow() {
        assertFalse(PlaybackDisplay.visible.value)
        val original = PlaybackDisplay.observe()
        val floating = PlaybackDisplay.observe()
        try {
            assertTrue(PlaybackDisplay.visible.value)
            original.close()
            original.close()
            assertTrue(PlaybackDisplay.visible.value)
            val replacement = PlaybackDisplay.observe()
            try {
                floating.close()
                assertTrue(PlaybackDisplay.visible.value)
            } finally {
                replacement.close()
            }
            assertFalse(PlaybackDisplay.visible.value)
        } finally {
            original.close()
            floating.close()
        }
    }

    @Test fun backgroundThrottlesSteadyPlaybackButNeverSleepsThroughPreload() {
        val duration = 90_000L
        assertEquals(100L, progressDelayMs(true, duration, 4_000))
        assertEquals(1_000L, progressDelayMs(false, duration, 4_000))
        assertEquals(350L, progressDelayMs(false, duration, 69_650))
        assertEquals(100L, progressDelayMs(false, duration, 69_999))
        assertEquals(1_000L, progressDelayMs(false, duration, 70_000))
        assertEquals(135L, progressDelayMs(false, duration, 87_865))
        assertEquals(100L, progressDelayMs(false, duration, 88_000))
        assertEquals(1_000L, progressDelayMs(false, 0, 0))
        assertEquals(1_000L, progressDelayMs(false, duration, Long.MIN_VALUE))
        assertEquals(1_000L, progressDelayMs(false, -1, Long.MAX_VALUE))
    }

    @Test fun hiddenClockProvidesConsecutiveSamplesBeforeNaturalTransition() {
        for (start in 0L until 1000L step 13) {
            var at = start
            var previous: Long? = null
            while (at < 90_000 && !canCrossfade(90_000, at, previous, true, false, true, true)) {
                previous = at
                at += progressDelayMs(false, 90_000, at)
            }
            assertTrue("position=$at, start=$start", at in 89_400L..89_499L)
        }
    }
}
