package cn.flc.bk.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class OutputFadeTest {
    @Test fun notificationAttenuatesBothDecksAndPreservesTheirCrossfade() {
        val gain = OutputGain()
        val from = gain.level(.65f)
        val before = gain.level(.35f)
        gain.duck(true)
        assertEquals(.13f, gain.volume(from), .0001f)
        assertEquals(.07f, gain.volume(before), .0001f)
        gain.duck(true)
        assertEquals(.2f, gain.volume(1f), .0001f)
        val later = gain.level(gain.volume(.9f))
        val silent = gain.level(gain.volume(0f))
        gain.duck(false)
        assertEquals(.9f, gain.volume(later), .0001f)
        assertEquals(0f, gain.volume(silent), .0001f)
        assertEquals(1f, gain.volume(1f), .0001f)
    }

    @Test fun pendingPlayDoesNotEraseTheOriginalDecodersPause() = runBlocking {
        val fade = OutputFade(this)
        val requested = PlaybackIntent()
        val silent = CompletableDeferred<Unit>()
        var ready = true
        var abandons = 0
        requested.request(false)
        fade.start(pausing = true, change = {
            silent.await()
            ready = false
        }) { abandons++ }
        requested.request(true) // Select B without having confirmed it yet.
        assertTrue(requested.requested)
        assertTrue(ready)
        assertFalse(fade.continues(ready))
        silent.complete(Unit)
        yield()
        assertFalse(ready)
        assertFalse(fade.continues(ready))
        assertEquals(1, abandons)
    }

    @Test fun reversingAPauseRetiresItsCallbackAndKeepsTheCurrentFocus() = runBlocking {
        val fade = OutputFade(this)
        val silent = CompletableDeferred<Unit>()
        val restored = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        fade.start(pausing = true, change = {
            silent.await()
            events += "pause"
        }) { events += "abandon" }
        assertFalse(fade.continues(true))
        fade.start(pausing = false, change = { restored.await() }) { events += "restored" }
        assertTrue(fade.continues(true))
        assertFalse(fade.continues(false))
        silent.complete(Unit)
        restored.complete(Unit)
        yield()
        assertEquals(listOf("restored"), events)
    }

    @Test fun synchronousResumeFromThePauseCallbackCannotLoseTheNewFocus() = runBlocking {
        val fade = OutputFade(this)
        val events = mutableListOf<String>()
        fade.start(pausing = true, change = {
            events += "pause"
            fade.start(pausing = false, change = { events += "play" }) { events += "restored" }
        }) { events += "abandon" }
        assertEquals(listOf("pause", "play", "restored"), events)
        assertTrue(fade.continues(true))
    }

    @Test fun cancelledCrossfadeCannotReleaseTheNextOutgoingDeck() = runBlocking {
        val fade = OutputFade(this)
        val first = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        val releases = mutableListOf<String>()
        fade.start(pausing = false, change = { first.await() }) { releases += "old callback" }
        fade.cancel()
        fade.start(pausing = false, change = { next.await() }) { releases += "latest callback" }
        first.complete(Unit)
        yield()
        assertTrue(releases.isEmpty())
        next.complete(Unit)
        yield()
        assertEquals(listOf("latest callback"), releases)
    }
}
