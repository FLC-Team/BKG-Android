package cn.flc.bk.player

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PlaybackStallTest {
    private data class Link(val id: Int)

    private val origin = Link(1)
    private val replacement = Link(2)
    private val route = PreloadRoute<Link>(reportsBlocked = true)

    private fun validate(link: Link) {
        route.available(link)
        route.capabilities(link, online = true, unmetered = true, suspended = false, congested = false)
        route.access(link, denied = false)
    }

    @Test fun bufferingFirstStillNeedsAnAccessibleUncongestedReplacement() = runBlocking {
        validate(origin)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            route.awaitStallHandover(origin, stallMs = 20L)
            route.validatedRoute
        }
        delay(50L)
        assertFalse(waiting.isCompleted)
        route.lost(origin)
        route.available(replacement)
        route.capabilities(replacement, true, true, false, false)
        route.access(origin, denied = false) // late permission for the retired route
        yield()
        assertFalse(waiting.isCompleted)
        route.access(replacement, denied = true)
        route.capabilities(replacement, true, true, false, true)
        route.access(replacement, denied = false)
        yield()
        assertFalse(waiting.isCompleted)
        route.capabilities(replacement, true, true, true, false)
        yield()
        assertFalse(waiting.isCompleted)
        route.capabilities(replacement, false, true, false, false)
        yield()
        assertFalse(waiting.isCompleted)
        route.capabilities(replacement, true, true, false, false)
        assertEquals(replacement, withTimeout(1_000L) { waiting.await() })
    }

    @Test fun handoverBeforeBufferingStillWaitsFromTheStartOfTheStall() = runBlocking {
        validate(origin)
        validate(replacement)
        val stallMs = 45L
        val start = System.nanoTime()
        withTimeout(1_000L) { route.awaitStallHandover(origin, stallMs) }
        assertTrue("replacement alone must not interrupt a brief buffer",
            System.nanoTime() - start >= stallMs * 1_000_000L)
        assertEquals(replacement, route.validatedRoute)
    }

    @Test fun revertingDuringBufferingAndRevalidatingTheSameNetworkCannotReleaseTheWait() = runBlocking {
        validate(replacement)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            route.awaitStallHandover(origin, stallMs = 20L)
            route.validatedRoute
        }
        validate(origin.copy())
        delay(50L)
        assertFalse(waiting.isCompleted)
        route.lost(origin)
        validate(origin.copy())
        yield()
        assertFalse(waiting.isCompleted)
        validate(replacement)
        assertEquals(replacement, withTimeout(1_000L) { waiting.await() })
    }

    @Test fun cancellingDuringEitherWaitSuppressesLaterHandover() = runBlocking {
        for (duringDelay in listOf(true, false)) {
            validate(if (duringDelay) replacement else origin)
            var resumed = false
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                route.awaitStallHandover(origin, stallMs = if (duringDelay) 500L else 10L)
                resumed = true
            }
            if (!duringDelay) delay(30L)
            assertFalse(waiting.isCompleted)
            withTimeout(250L) { waiting.cancelAndJoin() }
            validate(replacement)
            yield()
            assertTrue(waiting.isCancelled)
            assertFalse(resumed)
        }
    }
}
