package cn.flc.bk.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransitionDurationTest {
    @Test fun rendererFailureNeedsARecentNormalSpeedSampleWithUnplayedTimeToSpare() {
        val clock = PredecessorClock(10_000)
        assertNull(clock.retained(500, 1f))
        clock.sample(8_000, 500, 1f)
        assertEquals(8_000L, clock.retained(700, 1f))
        assertNull(clock.retained(499, 1f))
        assertNull(clock.retained(1_501, 1f))
        assertNull(clock.retained(700, 2f))
        clock.sample(9_600, 2_100, 1f)
        assertNull(clock.retained(2_400, 1f)) // within one public tick of a real transition
        assertNull(clock.retained(2_500, 1f))
        clock.sample(4_000, 2_800, 1.2f)
        assertNull(clock.retained(2_900, 1f))
        clock.sample(4_000, 2_900, 1f)
        clock.invalidate()
        assertNull(clock.retained(3_000, 1f))
    }

    private fun duration(
        auto: Boolean = true, smooth: Boolean = true, resume: Boolean = false, gapless: Boolean = false,
        playing: Boolean = true, ended: Boolean = false, repeat: Boolean = false
    ) = transitionDuration(smooth, auto, resume, gapless, playing, ended, repeat)

    @Test fun aNaturalTransitionCannotMixWithAGaplessJoinOrFadeAnEndedSource() {
        assertEquals(600L, duration())
        assertEquals(0L, duration(gapless = true))
        assertEquals(0L, duration(playing = false, ended = true))
        assertEquals(0L, duration(playing = false))
        assertEquals(0L, duration(smooth = false))
    }

    @Test fun manualAndQualityChangesKeepIndependentPolicies() {
        assertEquals(150L, duration(auto = false, gapless = true))
        assertEquals(0L, duration(auto = false, resume = true))
        assertEquals(0L, duration(auto = false, repeat = true))
        assertEquals(0L, duration(repeat = true))
        assertEquals(0L, duration(auto = false, smooth = false))
        assertEquals(150L, duration(auto = false, playing = false))
    }
}
