package cn.flc.bk.player

import cn.flc.bk.HistoryConsent
import org.junit.Assert.*
import org.junit.Test

class ListeningBoundaryTest {
    @Test fun pauseCanCrossTheThresholdBetweenTwoTicks() {
        val listen = Listening()
        listen.begin(16, 16, audible = true)
        for (time in 100L..29_900L step 100) {
            listen.sample(time, time, playing = true)
            assertFalse(listen.claim(120_000L))
        }
        listen.finish(30_050, 30_050, audible = true)
        assertEquals(30_034L, listen.elapsedMs)
        assertTrue(listen.claim(120_000L))
        // The delayed pause callback and later resume must not claim again.
        listen.finish(30_200, 30_200, audible = true)
        listen.begin(90_000, 30_200, audible = true)
        listen.finish(90_080, 30_280, audible = true)
        assertEquals(30_114L, listen.elapsedMs)
        assertFalse(listen.claim(120_000L))
    }

    @Test fun repeatedShortBurstsCountEvenWithoutAnyTickerTicks() {
        val listen = Listening()
        for (i in 0L until 10L) {
            listen.begin(i * 1_000, i * 50, audible = true)
            listen.begin(i * 1_000 + 20, i * 50 + 20, audible = true)
            listen.finish(i * 1_000 + 50, i * 50 + 50, audible = true)
            assertFalse(listen.sampling)
        }
        assertEquals(500L, listen.elapsedMs)
        assertTrue(listen.claim(1_000L))
    }

    @Test fun mutedAndSeekIntervalsAreNeverCredited() {
        val listen = Listening()
        listen.begin(0, 0, audible = false)
        listen.finish(2_000, 2_000, audible = true)
        assertEquals(0L, listen.elapsedMs)
        listen.begin(2_000, 2_000, audible = true)
        listen.finish(2_080, 2_080, audible = false)
        assertEquals(0L, listen.elapsedMs)
        listen.begin(2_200, 2_200, audible = true)
        listen.finish(2_250, 2_250, audible = true)
        // A small jump could fit the jitter allowance. Explicitly close the old interval first.
        listen.begin(2_250, 2_460, audible = true)
        listen.finish(2_290, 2_500, audible = true)
        assertEquals(90L, listen.elapsedMs)
        assertEquals(listOf(2_200L..2_250L, 2_460L..2_500L), listen.coverage())
        assertFalse(listen.claim(200L))
    }

    @Test fun qualityHandoffPreservesTheClaimButANewListenStartsFresh() {
        val old = Listening(elapsed = 29_950)
        old.begin(1_000, 65_000, audible = true)
        old.finish(1_060, 65_060, audible = true)
        assertTrue(old.claim(120_000L))
        old.begin(1_080, 65_000, audible = true)
        old.finish(1_250, 65_170, audible = true)
        assertFalse(old.claim(120_000L))
        val next = Listening()
        next.begin(1_270, 0, audible = true)
        next.finish(1_370, 100, audible = true)
        assertEquals(100L, next.elapsedMs)
        assertFalse(next.reported)
        assertTrue(next.claim(200L))
        assertFalse(next.claim(200L))
    }

    @Test fun muteRecheckIsBoundedToTheFinalWindowOfAnUnclaimedListen() {
        assertFalse(Listening(28_899).nearClaim(180_000L))
        assertTrue(Listening(28_900).nearClaim(180_000L))
        assertTrue(Listening(29_000).nearClaim(0L))
        assertTrue(Listening(3_900).nearClaim(10_000L))
        assertFalse(Listening(5_000, reported = true).nearClaim(10_000L))
    }

    @Test fun mutedStoppedSeekAndDelayedSamplesDoNotClaimOrCreditOnlineTime() {
        val period = HistoryConsent()
        val listen = Listening(elapsed = 60_000, reported = true, syncElapsed = 29_950)
        assertFalse(listen.nearClaim(120_000))
        assertTrue(listen.nearClaim(120_000, period))
        listen.begin(0, 0, true, period)
        assertNull(listen.sample(1_000, 1_000, playing = false, consent = period))
        assertNull(listen.sample(2_000, 2_000, true, consent = period))
        assertNull(listen.sample(2_500, 2_000, true, consent = period))
        assertNull(listen.sample(2_560, 40_000, true, consent = period))
        assertNull(listen.sample(8_000, 45_440, true, consent = period))
        assertEquals(29_950L, listen.syncElapsedMs)
        assertSame(period, listen.finish(8_050, 45_490, true, consent = period))
        assertNull(listen.finish(8_100, 45_540, true, consent = period))
        assertFalse(listen.nearClaim(120_000, period))
    }

    @Test fun jitterWithinAnEnabledPeriodDoesNotLoseTimeEveryOtherTick() {
        val period = HistoryConsent()
        val listen = Listening()
        listen.begin(0, 0, true, period)
        for (time in 100L until 30_000L step 100L) {
            val position = if (time % 200 == 0L) time else time + 50
            assertNull(listen.sample(time, position, true, consent = period))
            assertEquals(time, listen.syncElapsedMs)
        }
        assertSame(period, listen.finish(30_000, 30_000, true, consent = period))
        assertEquals(30_000L, listen.syncElapsedMs)
        assertEquals(listen.elapsedMs, listen.syncElapsedMs)
    }

    @Test fun aPositionLeadWhileDisabledCannotCarryIntoTheEnabledPeriod() {
        val period = HistoryConsent()
        val listen = Listening()
        listen.begin(0, 0, true)
        assertNull(listen.sample(500, 900, true, consent = period))
        assertNull(listen.finish(1_000, 901, true, consent = period))
        assertEquals(1L, listen.syncElapsedMs)
    }
}
