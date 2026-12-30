package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class ControlPolicyTest {
    private val original = Track("local:a", "A")
    private val playing = PlaybackState(listOf(original), currentIndex = 0, playing = true, playWhenReady = true)
    private val auto = ControlPreferences(autoHide = true)

    private fun PlaybackState.canHide(
        preferences: ControlPreferences = auto,
        foreground: Boolean = true,
        reading: Boolean = false,
        busy: Boolean = false
    ) = allowControlTimeout(preferences, foreground, reading, busy)

    @Test fun missingOrUnknownDensityKeepsOriginalControlsAndAutohideIsOptIn() {
        assertEquals(ControlPreferences(), ControlPreferences.from(null, false))
        assertEquals("full", ControlPreferences.from("old", true).density)
        assertEquals("compact", ControlPreferences.from("compact", false).density)
        assertFalse(playing.canHide(ControlPreferences()))
        assertFalse(playing.canHide(ControlPreferences(compact = true)))
        assertTrue(playing.canHide(auto.copy(compact = true)))
    }

    @Test fun onlyConfirmedUninterruptedPlaybackCanTimeOut() {
        assertTrue(playing.canHide())
        assertFalse(playing.copy(playing = false).canHide())
        assertFalse(playing.copy(playWhenReady = false).canHide())
        val paused = playing.copy(playing = false, playWhenReady = false)
        assertTrue(paused.canHide())
        assertFalse(paused.copy(interrupted = true).canHide())
        assertFalse(paused.canHide(auto.copy(show = false)))
        assertFalse(playing.canHide(auto.copy(show = false)))
        assertFalse(playing.copy(currentIndex = -1).canHide())
        assertFalse(playing.copy(pending = original.copy(id = "local:b")).canHide())
        assertFalse(playing.copy(changingQuality = true).canHide())
        assertFalse(playing.copy(error = "retry").canHide())
    }

    @Test fun screenReadingAndInteractionsOverrideBothLayoutsEvenInPowerSave() {
        for (compact in listOf(true, false)) {
            val prefs = auto.copy(compact = compact)
            val powerSave = playing.copy(lowPower = true)
            assertTrue(powerSave.canHide(prefs))
            assertFalse(powerSave.canHide(prefs, reading = true))
            assertFalse(powerSave.canHide(prefs, foreground = false))
            assertFalse(powerSave.canHide(prefs, busy = true))
        }
    }

    @Test fun freshInteractionRestartsTheEntireDelayAndRespectsLongerSystemTimeout() {
        val clock = ControlClock()
        clock.restart(1_000L)
        assertEquals(3_000L, clock.remaining(1_000L, CONTROLS_IDLE_MS))
        assertEquals(1L, clock.remaining(3_999L, CONTROLS_IDLE_MS))
        clock.restart(3_999L)
        assertEquals(2_999L, clock.remaining(4_000L, CONTROLS_IDLE_MS))
        assertEquals(0L, clock.remaining(6_999L, CONTROLS_IDLE_MS))
        assertEquals(0L, clock.remaining(7_999L, CONTROLS_IDLE_MS))
        assertEquals(6_000L, clock.remaining(7_999L, 10_000L))
    }
}
