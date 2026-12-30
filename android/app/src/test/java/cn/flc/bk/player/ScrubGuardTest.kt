package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class ScrubGuardTest {
    private val target = SeekTarget(17, 2)

    @Test fun lastWindowOwnsTheHoldEvenWhenBothDisplayTheSameFrame() {
        val guard = ScrubGuard()
        val first = guard.begin(target, 5)
        val latest = guard.begin(target, 5)
        assertFalse(guard.release(first))
        assertTrue(guard.held)
        assertTrue(guard.release(latest))
        assertFalse(guard.held)
        assertFalse(guard.release(latest))
    }

    @Test fun anotherSeekReindexedQueueOrReplayCannotAcceptAnOldPosition() {
        val guard = ScrubGuard()
        val drag = guard.begin(target, 5)
        assertTrue(drag.matches(17, 2, 5))
        assertFalse(drag.matches(17, 2, 6))
        assertFalse(drag.matches(17, 1, 5))
        assertFalse(drag.matches(18, 2, 5))
        guard.cancel()
        assertFalse(guard.held)
        assertFalse(guard.release(drag))
    }

    @Test fun retiredServicesCannotCancelANewSession() {
        val old = ScrubGuard().begin(target, 5)
        val next = ScrubGuard()
        val current = next.begin(target, 5)
        assertFalse(next.release(old))
        assertTrue(next.held)
        assertTrue(next.release(current))
    }
}
