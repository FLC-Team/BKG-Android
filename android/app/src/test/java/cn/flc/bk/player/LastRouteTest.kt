package cn.flc.bk.player

import androidx.media3.common.PlaybackException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class LastRouteTest {
    // Android can report a new Network instance for the same underlying link.
    private data class Link(val id: Int)

    private val b = Link(2)
    private val c = Link(3)
    private val route = PreloadRoute<Link>(reportsBlocked = true)
    private val intent = PlaybackIntent().apply { request(true) }
    private val track = Track("kg::5:1", "甲", audioId = "5", albumId = "1")
    private val queue = PlayQueue(listOf(track, Track("kg::6:1", "乙", audioId = "6")), index = 0)
    private val attempts = NavigationAttempts()
    private val current = PlaybackService.Request(checkNotNull(queue.at(0)), resume = true, navigation = attempts)
    private val repair = checkNotNull(current.planRecovery(true, false, true, intent))
    private val grants = mutableListOf<Link?>()

    @Test fun onlyNewPlaybackCreditAndConnectionFailuresPermitAnotherHandover() {
        val heard = Listening(elapsed = 51_000L)
        val stream = RepairedStream(b, heard.elapsedMs)
        val timeout = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        heard.begin(0, 9_000, true)
        heard.finish(80, 68_000, true) // seek
        assertEquals(51_000L, heard.elapsedMs)
        heard.begin(40_000, 68_000, true) // long pause
        for (i in 1..19) heard.sample(40_000L + i * 1_000, 68_000L + i * 1_000, true)
        heard.sample(59_999, 87_999, true)
        assertFalse(stream.canHandover(heard.elapsedMs, timeout))
        heard.finish(60_000, 88_000, true)
        assertTrue(stream.canHandover(heard.elapsedMs, timeout))
        assertTrue(stream.canHandover(heard.elapsedMs, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertFalse(stream.canHandover(heard.elapsedMs, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertFalse(stream.canHandover(heard.elapsedMs, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertFalse(RepairedStream(c, heard.elapsedMs).canHandover(heard.elapsedMs, timeout))
    }

    private fun validate(link: Link) {
        route.available(link)
        route.capabilities(link, online = true, unmetered = true, suspended = false, congested = false)
        route.access(link, denied = false)
    }

    /** Exercise the actual grant gate. No resolver should be reached on the excluded route. */
    private suspend fun load(
        candidate: CandidateLoad<PlaybackService.Request>, timeoutMs: Long = 3_000L,
        focusRegistered: () -> Boolean = { false }, valid: () -> Boolean = { true }
    ) = catalogueSource(candidate.request.choice.track, "320", false, { error("no lookup") }, {
        candidate.awaitContinuation(route, intent, true, timeoutMs, publish = {},
            focusRegistered = focusRegistered, excluding = b) { valid() }
    }, { selected, quality ->
        assertSame(track, selected)
        assertEquals("320", quality)
        assertTrue(intent.allowsResume)
        grants.add(route.validatedRoute)
        PlaybackSource("https://example.invalid")
    })

    @Test fun revalidatedOldRouteCannotGrantButANewRouteOfTheSameTypeCan() = runBlocking {
        validate(b)
        assertEquals(b, route.validatedRoute)
        val candidate = CandidateLoad(repair, false)
        val result = async(start = CoroutineStart.UNDISPATCHED) { load(candidate) }
        assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
        route.lost(b)
        assertNull(route.validatedRoute)
        validate(b.copy())
        assertTrue(route.allowsPlayback(true))
        assertFalse(route.allowsPlayback(true, excluding = b))
        yield()
        assertFalse(result.isCompleted)
        route.available(c)
        route.capabilities(c, true, true, false, false)
        route.access(b, false)
        route.lost(b)
        assertNull(route.validatedRoute)
        route.capabilities(c, true, true, false, true)
        route.access(c, false)
        assertTrue(route.allowsPlayback(false))
        assertNull(route.validatedRoute)
        route.capabilities(c, false, true, false, false)
        route.capabilities(b, true, true, false, false)
        yield()
        assertNull(route.validatedRoute)
        assertFalse(result.isCompleted)
        assertTrue(grants.isEmpty())
        route.capabilities(c, true, true, false, false)
        assertNotNull(withTimeout(1_000) { result.await() })
        assertEquals(listOf(c), grants)
        assertEquals(PlaybackLoadStage.RESOLVING, candidate.loadStage)
        assertTrue(attempts.canRecover)
        assertSame(attempts, repair.confirmedNavigation)
    }

    @Test fun aResetGrantCannotReuseEitherRejectedRouteWhileFocusChanges() = runBlocking {
        val a = Link(1)
        validate(b)
        val candidate = CandidateLoad(repair, false)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            candidate.awaitContinuation(route, intent, true, 3_000L, publish = {},
                excluding = a, resetRoute = b) { true }
        }
        assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
        validate(a.copy())
        yield()
        assertFalse(result.isCompleted)
        assertTrue(intent.interrupt())
        validate(c)
        yield()
        assertFalse(result.isCompleted)
        validate(b.copy())
        assertTrue(intent.regain())
        yield()
        assertFalse(result.isCompleted)
        validate(c)
        assertTrue(withTimeout(1_000) { result.await() })
        assertEquals(PlaybackLoadStage.RESOLVING, candidate.loadStage)
        assertSame(c, route.validatedRoute)
        assertSame(attempts, candidate.request.confirmedNavigation)
        assertTrue(attempts.canRecover)
    }

    @Test fun focusReturnMustRecheckTheReplacementBeforeGranting() = runBlocking {
        validate(c)
        assertTrue(intent.interrupt())
        val candidate = CandidateLoad(repair, false)
        val result = async(start = CoroutineStart.UNDISPATCHED) { load(candidate) }
        assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
        validate(b.copy())
        assertTrue(intent.regain())
        yield()
        assertFalse(result.isCompleted)
        assertTrue(grants.isEmpty())
        validate(c)
        assertNotNull(withTimeout(1_000) { result.await() })
        assertEquals(listOf(c), grants)
    }

    @Test fun excludedRouteCannotExtendTheDeadlineWhileFocusIsAway() = runBlocking {
        for (onlyOld in listOf(true, false)) {
            validate(if (onlyOld) b else c)
            assertTrue(intent.interrupt())
            val deadline = CompletableDeferred<Unit>()
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                load(CandidateLoad(repair, false), timeoutMs = 25L, focusRegistered = {
                    deadline.complete(Unit)
                    true
                })
            }
            if (!onlyOld) {
                // Only C was usable when the timer expired. C -> B must retire
                // the focus-only wait even if both callbacks report unmetered.
                withTimeout(1_000) { deadline.await() }
                assertFalse(result.isCompleted)
                validate(b.copy())
            }
            assertNull(withTimeout(1_000) { result.await() })
            validate(c)
            assertTrue(intent.regain())
            assertTrue(grants.isEmpty())
        }
    }

    @Test fun cancellationPauseAndStaleCandidatesCannotUseALaterReplacement() = runBlocking {
        for (stop in listOf("cancel", "pause", "headset", "replaced")) {
            intent.request(true)
            validate(b)
            var valid = true
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                load(CandidateLoad(repair, false)) { valid }
            }
            assertFalse(result.isCompleted)
            when (stop) {
                "cancel" -> result.cancelAndJoin()
                "pause" -> intent.request(false)
                "headset" -> intent.press(7)
                "replaced" -> valid = false
            }
            validate(c)
            if (stop != "cancel") assertNull(withTimeout(1_000) { result.await() })
            assertTrue(grants.isEmpty())
        }
    }

    @Test fun onlyAConfirmedStreamRepairMayExcludeARoute() = runBlocking {
        validate(c)
        val automatic = PlaybackService.Request(checkNotNull(queue.navigate(1, auto = true)),
            automatic = true, navigation = attempts, recovered = true)
        val opening = current.copy(reopening = true)
        val noWait = { error("ineligible route exclusion cannot create a wait") }
        for ((request, repairing, preview) in listOf(
            Triple(repair, false, false),
            Triple(repair, true, true),
            Triple(current, true, false),
            Triple(automatic, true, false),
            Triple(opening, false, false),
            Triple(opening.copy(recovered = true), true, false)
        )) {
            assertFalse(CandidateLoad(request, preview).awaitContinuation(route, intent,
                repairing, 0L, noWait, excluding = b) { true })
        }
        assertTrue(attempts.canRecover)
        route.capabilities(c, true, true, false, true)
        assertTrue(CandidateLoad(opening, false).awaitContinuation(route, intent,
            false, 0L, noWait) { true })
    }
}
