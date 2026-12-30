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
import uniffi.bk_core.ApiException

class PlaybackContinuationTest {
    private val current = Track("kg::5:1", "甲", audioId = "5", albumId = "1")
    private val next = Track("kg::6:1", "乙", audioId = "6", albumId = "1")
    private val queue = PlayQueue(listOf(current, next), index = 0, priority = listOf(1))
    private val intent = PlaybackIntent().apply { request(true) }
    private val continuation = PlaybackService.Request(
        checkNotNull(queue.navigate(1, auto = true)), automatic = true,
        signal = .7, navigation = NavigationAttempts()
    )
    private val active = PlaybackService.Request(checkNotNull(queue.at(0)), resume = true)
    private val wifi = PreloadRoute<Int>(reportsBlocked = false).apply {
        available(1)
        capabilities(1, online = true, unmetered = true, suspended = false, congested = false)
    }

    private fun PlaybackService.Request.repair(
        confirmed: Boolean = false, matched: Boolean = false, sameQuality: Boolean = true,
        route: PreloadRoute<*>? = wifi
    ): PlaybackService.Request? = runBlocking {
        // A zero wait preserves the immediate eligibility checks, including an unavailable route.
        val repair = planRecovery(confirmed, matched, sameQuality, intent) ?: return@runBlocking null
        val candidate = CandidateLoad(repair, preview = false)
        repair.takeIf { candidate.awaitContinuation(route, intent, true, 0L, {}) { true } }
    }

    @Test fun earlyGrantFailureChangesOnlyTheConnectionOfAnExistingAutomaticRepair() {
        val reset = IllegalStateException("模拟响应前中断", ApiException.PlaybackConnectionInterrupted())
        val repair = checkNotNull(continuation.planRecovery(false, false, true, intent))
        assertTrue(repair.freshHandoverGrant(reset))
        assertNull(repair.planRecovery(false, false, true, intent))
        assertFalse(continuation.freshHandoverGrant(reset))
        assertFalse(repair.copy(automatic = false).freshHandoverGrant(reset))
        assertFalse(active.copy(recovered = true).freshHandoverGrant(reset))
        assertFalse(repair.copy(choice = repair.choice.copy(localOnly = true)).freshHandoverGrant(reset))
        assertFalse(repair.freshHandoverGrant(IllegalStateException("网关响应", ApiException.PlaybackUnavailable())))
        assertFalse(repair.freshHandoverGrant(IllegalStateException("读取超时", ApiException.Timeout())))
        assertFalse(repair.freshHandoverGrant(null))
    }

    @Test fun anErrorBeforeTheLostCallbackDoesNotSpendTheOnlyRepairOnTheOldLink() = runBlocking {
        val attempts = checkNotNull(continuation.navigation)
        val plan = checkNotNull(continuation.planRecovery(false, false, true, intent))
        val candidate = CandidateLoad(plan, preview = false)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            candidate.awaitContinuation(wifi, intent, true, publish = {}) { true }
        }
        assertFalse(result.isCompleted)
        assertTrue(attempts.canRecover)
        assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
        wifi.lost(1)
        wifi.available(2)
        wifi.capabilities(1, true, true, false, false)
        assertNull(kotlinx.coroutines.withTimeoutOrNull(350) { result.await() })
        assertTrue(attempts.canRecover)
        wifi.capabilities(2, true, false, false, false)
        assertTrue(withTimeout(1_000) { result.await() })
        assertFalse(attempts.canRecover)
        assertEquals(PlaybackLoadStage.RESOLVING, candidate.loadStage)
    }

    @Test fun explicitPauseDuringRouteRecheckPreservesTheBudget() = runBlocking {
        val attempts = checkNotNull(continuation.navigation)
        val plan = checkNotNull(continuation.planRecovery(false, false, true, intent))
        val candidate = CandidateLoad(plan, preview = false)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            candidate.awaitContinuation(wifi, intent, true, publish = {}) { true }
        }
        intent.request(false)
        assertFalse(withTimeout(1_000) { result.await() })
        assertTrue(attempts.canRecover)
    }

    @Test fun oldStreamFailureWaitsForAccessAndValidationWithoutAnotherPlayerError() = runBlocking {
        val route = PreloadRoute<Int>(reportsBlocked = true)
        route.available(1)
        route.access(1, false)
        route.capabilities(1, true, true, false, false)
        route.lost(1)
        val plan = checkNotNull(active.planRecovery(true, false, true, intent))
        val candidate = CandidateLoad(plan, preview = false)
        val stages = mutableListOf<PlaybackLoadStage?>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            candidate.awaitContinuation(route, intent, true, publish = { stages.add(candidate.loadStage) }) { true }
        }
        assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
        assertFalse(candidate.sourceReady(candidate))
        route.available(2)
        route.capabilities(2, true, false, false, false)
        route.access(1, false)
        route.lost(1)
        yield()
        assertFalse(result.isCompleted)
        route.access(2, false)
        assertTrue(withTimeout(1_000) { result.await() })
        assertTrue(candidate.sourceReady(candidate))
        assertEquals(listOf(PlaybackLoadStage.WAITING_FOR_NETWORK, PlaybackLoadStage.RESOLVING), stages)
        assertSame(active.choice, candidate.request.choice)
        assertTrue(candidate.request.resume && candidate.request.onlineOnly)
        assertNull(candidate.request.repair(confirmed = true))
    }

    @Test fun automaticGrantWaitsBeforeResolutionAndOnlyTheRepairUsesTheBudget() = runBlocking {
        val route = PreloadRoute<Int>(reportsBlocked = false)
        val attempts = checkNotNull(continuation.navigation)
        var calls = 0
        suspend fun load(candidate: CandidateLoad<PlaybackService.Request>, repairing: Boolean) =
            catalogueSource(next, "320", false, { error("no index") }, {
                candidate.awaitContinuation(route, intent, repairing, publish = {}) { true }
            }, { track, quality ->
                assertSame(next, track)
                assertEquals("320", quality)
                calls++
                PlaybackSource("https://example.invalid")
            })
        for (repairing in listOf(false, true)) {
            val request = if (repairing) checkNotNull(continuation.planRecovery(false, false, true, intent))
                else continuation
            val candidate = CandidateLoad(request, preview = false)
            val result = async(start = CoroutineStart.UNDISPATCHED) { load(candidate, repairing) }
            assertTrue(attempts.canRecover)
            assertEquals(if (repairing) 1 else 0, calls)
            assertEquals("等待网络恢复 · 乙", PlaybackState(pending = next, loadStage = candidate.loadStage).loadingNotice(true))
            route.available(3)
            route.capabilities(3, true, false, false, false)
            assertNotNull(withTimeout(1_000) { result.await() })
            route.lost(3)
            assertEquals(!repairing, attempts.canRecover)
        }
        assertEquals(2, calls)
        assertEquals(listOf(1), queue.priority)
        assertNull(continuation.repair())
    }

    @Test fun congestionDoesNotBlockTheFirstGrantAndOfflinePauseCannotStartAWait() = runBlocking {
        val route = PreloadRoute<Int>(reportsBlocked = false)
        route.available(1)
        route.capabilities(1, true, false, false, true)
        val candidate = CandidateLoad(continuation, preview = false)
        val noWait = { error("unexpected network wait") }
        assertEquals(Network.OFFLINE, route.usable)
        assertTrue(candidate.awaitContinuation(route, intent, false, 0L, noWait) { true })
        assertNull(continuation.repair(route = route))
        assertTrue(intent.interrupt())
        assertTrue(candidate.awaitContinuation(route, intent, false, 0L, noWait) { true })
        intent.request(false)
        route.lost(1)
        assertFalse(candidate.awaitContinuation(route, intent, false, 0L, noWait) { true })
        assertTrue(CandidateLoad(continuation.copy(navigation = null), false)
            .awaitContinuation(route, intent, false, 0L, noWait) { true })
        assertTrue(CandidateLoad(continuation, true).awaitContinuation(route, intent, false, 0L, noWait) { true })
    }

    @Test fun cancelledPausedOrExpiredWaitCannotSpendTheRetryOnALaterRoute() = runBlocking {
        val attempts = checkNotNull(continuation.navigation)
        for (stop in listOf("cancel", "pause", "headset", "retired", "timeout")) {
            val route = PreloadRoute<Int>(reportsBlocked = false)
            val plan = checkNotNull(continuation.planRecovery(false, false, true, intent))
            val candidate = CandidateLoad(plan, preview = false)
            var current = true
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                candidate.awaitContinuation(route, intent, true, if (stop == "timeout") 20L else 1_000L, {}) { current }
            }
            assertFalse(result.isCompleted)
            when (stop) {
                "cancel" -> result.cancelAndJoin()
                "pause" -> intent.request(false)
                "headset" -> intent.press(7)
                "retired" -> current = false
                "timeout" -> assertFalse(withTimeout(500) { result.await() })
            }
            route.available(2)
            route.capabilities(2, true, true, false, false)
            if (stop != "cancel") assertFalse(result.await())
            assertTrue(attempts.canRecover)
            intent.request(true)
        }
        assertNotNull(continuation.repair())
    }

    @Test fun losingTheReplacementDuringInterruptionRequiresAnotherValidatedRoute() = runBlocking {
        val route = PreloadRoute<Int>(reportsBlocked = false)
        val candidate = CandidateLoad(continuation, preview = false)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            candidate.awaitContinuation(route, intent, false, publish = {}) { true }
        }
        assertTrue(intent.interrupt())
        route.available(2)
        route.capabilities(2, true, false, false, false)
        yield()
        assertFalse(result.isCompleted)
        route.lost(2)
        assertTrue(intent.regain())
        yield()
        assertFalse(result.isCompleted)
        route.available(3)
        route.capabilities(3, true, true, false, false)
        assertTrue(withTimeout(1_000) { result.await() })
    }

    @Test fun transientFocusLossBeforeFailureHoldsBothKindsOfRepairWithoutIssuingAGrant() = runBlocking {
        val budget = checkNotNull(continuation.navigation)
        for (confirmed in listOf(true, false)) {
            val request = if (confirmed) active else continuation
            assertTrue(intent.interrupt())
            val plan = checkNotNull(request.planRecovery(confirmed, false, true, intent))
            val candidate = CandidateLoad(plan, preview = false)
            var grants = 0
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                catalogueSource(plan.choice.track, "320", false, { error("no local lookup") }, {
                    candidate.awaitContinuation(wifi, intent, true, publish = {}) { true }
                }, { track, quality ->
                    assertTrue(intent.allowsResume)
                    assertSame(request.choice.track, track)
                    assertEquals("320", quality)
                    grants++
                    PlaybackSource("https://example.invalid")
                })
            }
            assertFalse(result.isCompleted)
            assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
            assertFalse(candidate.sourceReady(candidate))
            assertTrue(budget.canRecover)
            assertEquals(0, grants)
            if (!confirmed) wifi.lost(1)
            assertTrue(intent.regain())
            if (!confirmed) {
                yield()
                assertFalse(result.isCompleted)
                assertTrue(budget.canRecover)
                assertEquals(0, grants)
                wifi.available(2)
                wifi.capabilities(2, true, false, false, false)
            }
            assertNotNull(withTimeout(1_000) { result.await() })
            assertTrue(candidate.sourceReady(candidate))
            assertEquals(1, grants)
            assertEquals(confirmed, budget.canRecover)
        }
        assertNull(continuation.repair())
    }

    @Test fun aRepairHeldOnlyForFocusCannotSurvivePauseCancellationOrExpiry() = runBlocking {
        val attempts = checkNotNull(continuation.navigation)
        for (stop in listOf("pause", "headset", "replaced", "cancel", "timeout")) {
            intent.request(true)
            assertTrue(intent.interrupt())
            val plan = checkNotNull(continuation.planRecovery(false, false, true, intent))
            val candidate = CandidateLoad(plan, preview = false)
            var current = true
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                candidate.awaitContinuation(wifi, intent, true, if (stop == "timeout") 20L else 1_000L, {}) { current }
            }
            assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
            when (stop) {
                "pause" -> intent.request(false)
                "headset" -> intent.press(7)
                "replaced" -> current = false
                "cancel" -> result.cancelAndJoin()
                "timeout" -> assertFalse(withTimeout(500) { result.await() })
            }
            intent.regain()
            if (stop != "cancel") assertFalse(withTimeout(500) { result.await() })
            assertFalse(candidate.sourceReady(candidate))
            assertTrue(attempts.canRecover)
        }
        assertTrue(intent.interrupt())
        val plan = checkNotNull(continuation.planRecovery(false, false, true, intent))
        assertFalse(CandidateLoad(plan, false).awaitContinuation(null, intent, true,
            publish = { error("a missing route cannot start a wait") }) { true })
        assertTrue(attempts.canRecover)
    }

    @Test fun onlyARegisteredInterruptionCanWaitPastTheDeadlineAndItCannotRenewTheRoute() = runBlocking {
        for (outcome in listOf("gain", "offline", "pause", "cancel", "replaced", "offlineAtDeadline")) {
            val budget = NavigationAttempts()
            val route = PreloadRoute<Int>(reportsBlocked = false)
            route.available(1)
            if (outcome != "offlineAtDeadline") route.capabilities(1, true, true, false, false)
            intent.request(true)
            assertTrue(intent.interrupt())
            val candidate = CandidateLoad(continuation.copy(navigation = budget, recovered = true), false)
            var current = true
            val deadline = CompletableDeferred<Unit>()
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                candidate.awaitContinuation(route, intent, true, 25L, publish = {}, focusRegistered = {
                    deadline.complete(Unit)
                    true
                }) { current }
            }
            if (outcome == "offlineAtDeadline") {
                assertFalse(withTimeout(1_000) { result.await() })
                assertTrue(budget.canRecover)
                intent.regain()
                continue
            }
            withTimeout(1_000) { deadline.await() }
            assertFalse(result.isCompleted)
            assertTrue(budget.canRecover)
            assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
            when (outcome) {
                "offline" -> route.lost(1)
                "pause" -> intent.request(false)
                "cancel" -> result.cancelAndJoin()
                "replaced" -> current = false
            }
            if (outcome == "offline") assertFalse(withTimeout(1_000) { result.await() })
            intent.regain()
            if (outcome != "cancel") assertEquals(outcome == "gain", withTimeout(1_000) { result.await() })
            assertEquals(outcome != "gain", budget.canRecover)
        }
    }

    @Test fun reopeningAnOnlineRowWaitsForAFirstGrantAndKeepsItsIntent() = runBlocking {
        val route = PreloadRoute<Int>(reportsBlocked = true)
        val request = active.copy(reopening = true)
        val candidate = CandidateLoad(request, preview = false)
        val leaseCalls = mutableListOf<Long>()
        val lease = ContinuationLease({ leaseCalls.add(it) }, { leaseCalls.add(0L) })
        lease.update(request, true, intent)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            candidate.awaitContinuation(route, intent, false, publish = {}) { true }
        }
        assertEquals(PlaybackLoadStage.WAITING_FOR_NETWORK, candidate.loadStage)
        route.available(1)
        route.capabilities(1, true, false, false, true)
        yield()
        assertFalse(result.isCompleted)
        route.access(1, denied = false)
        assertTrue(withTimeout(1_000) { result.await() })
        assertFalse(route.allowsPlayback(true))
        assertSame(active.choice, candidate.request.choice)
        assertFalse(request.recovered || request.automatic)
        assertNull(request.navigation)
        lease.update(null, false, intent)
        assertEquals(listOf(40_000L, 0L), leaseCalls)
        route.lost(1)
        assertFalse(CandidateLoad(request, false).awaitContinuation(route, intent, false, 20L, {}) { true })
        intent.request(false)
        assertFalse(CandidateLoad(request, false).awaitContinuation(route, intent, false,
            publish = { error("pause vetoes the wait") }) { true })
    }

    @Test fun validatedReplacementCanRepairDuringPreloadDebounceWithoutStartingSpeculativeIo() {
        val route = PreloadRoute<Int>(reportsBlocked = true)
        route.available(1)
        route.access(1, denied = false)
        route.capabilities(1, online = true, unmetered = true, suspended = false, congested = false)
        route.available(2)
        val waiting = PreloadConditions(route.usable)
        assertEquals(Network.OFFLINE, waiting.network)
        assertNull(active.repair(confirmed = true, route = route))
        route.capabilities(2, online = true, unmetered = false, suspended = false, congested = false)
        route.access(1, denied = false)
        assertNull(continuation.repair(route = route)) // the old route cannot authorize the new one
        route.access(2, denied = false)
        route.lost(1)
        // Only actual playback may continue before the monitor's delayed publication.
        assertFalse(PreloadPolicy(unmeteredOnly = false).allowsNetwork(waiting))
        assertNull(continuation.copy(navigation = null).repair(route = route))
        val repair = checkNotNull(continuation.repair(route = route))
        assertSame(continuation.choice, repair.choice)
        assertSame(continuation.navigation, repair.navigation)
        assertNull(continuation.repair(route = route))
        assertNull(repair.repair(route = route))
        assertNotNull(active.repair(confirmed = true, route = route))
        assertEquals(listOf(1), queue.priority)
    }

    @Test fun liveRouteNeverRestartsPlaybackAfterPauseInterruptionRevocationOrMonitorClose() {
        val route = PreloadRoute<Int>(reportsBlocked = true)
        route.available(2)
        route.capabilities(2, online = true, unmetered = true, suspended = false, congested = false)
        route.access(2, denied = false)
        assertTrue(intent.interrupt())
        assertNull(active.repair(confirmed = true, route = route))
        intent.request(false)
        assertFalse(intent.regain())
        assertNull(continuation.repair(route = route))
        intent.request(true)
        route.access(2, denied = true)
        assertNull(continuation.repair(route = route))
        route.access(2, denied = false)
        assertNull(continuation.repair(route = null))
        route.capabilities(2, online = true, unmetered = true, suspended = true, congested = false)
        assertNull(continuation.repair(route = route))
        route.capabilities(2, online = true, unmetered = true, suspended = false, congested = false)
        assertNotNull(continuation.repair(route = route)) // none of the vetoes spent the budget
        route.lost(2)
        assertNull(active.repair(confirmed = true, route = route))
    }

    @Test fun repairGrantMustKnowTheResetRouteAndShareTheOriginalDeadline() {
        val repair = checkNotNull(active.planRecovery(true, false, true, intent))
        val reset = IllegalStateException("模拟取址连接中断", ApiException.PlaybackConnectionInterrupted())
        assertNull(repair.reconnectBudget(reset, 100L, true, intent))
        assertEquals(5_000L, repair.reconnectBudget(reset, 2_500L, true, intent, resetRoute = 1))
        assertNull(repair.reconnectBudget(reset, 7_500L, true, intent, resetRoute = 1))
        assertNull(repair.reconnectBudget(reset, 100L, false, intent, resetRoute = 1))
        for (invalid in listOf(active, active.copy(reopening = true), repair.copy(reopening = true),
            repair.copy(choice = checkNotNull(queue.at(1))), repair.copy(choice = repair.choice.copy(localOnly = true)),
            repair.copy(automatic = true), continuation.copy(recovered = true))) {
            assertNull(invalid.reconnectBudget(reset, 100L, true, intent, resetRoute = 1))
        }
        for (error in listOf(ApiException.Timeout(), ApiException.PlaybackUnavailable(), ApiException.Network(),
            ApiException.Denied(), ApiException.RateLimited(), ApiException.SessionExpired())) {
            val failure = IllegalStateException("取址失败", error)
            assertNull(repair.reconnectBudget(failure, 100L, true, intent, resetRoute = 1))
        }
        assertNotNull(intent.press(3))
        assertNull(repair.reconnectBudget(reset, 100L, true, intent, resetRoute = 1))
        intent.request(false)
        assertNull(repair.reconnectBudget(reset, 100L, true, intent, resetRoute = 1))
    }

    @Test fun manualPickUsesTheOriginalDeadlineAndOnlyRetriesAnEarlyGrantReset() = runBlocking {
        val reset = IllegalStateException("模拟取址连接中断", ApiException.PlaybackConnectionInterrupted())
        val pick = PlaybackService.Request(checkNotNull(queue.at(1)), manualSelection = true)
        assertEquals(5_000L, pick.reconnectBudget(reset, 2_500, true, intent))
        assertNull(pick.reconnectBudget(reset, 7_500, true, intent))
        assertNull(pick.reconnectBudget(reset, 100, false, intent))
        assertNull(pick.reconnectBudget(reset, 100, true, intent, resetRoute = 1))
        for (other in listOf(pick.copy(manualSelection = false), pick.copy(automatic = true),
            pick.copy(onlineOnly = true), pick.copy(recovered = true), pick.copy(replayAt = 0),
            pick.copy(choice = pick.choice.copy(localOnly = true)))) {
            assertNull(other.reconnectBudget(reset, 100, true, intent))
        }
        for (error in listOf(ApiException.Timeout(), ApiException.PlaybackUnavailable(), ApiException.Network(),
            ApiException.RateLimited(), ApiException.Denied(), ApiException.SessionExpired())) {
            assertNull(pick.reconnectBudget(IllegalStateException("取址失败", error), 100, true, intent))
        }
        val retry = CandidateLoad(pick.copy(onlineOnly = true), preview = false)
        assertTrue(retry.awaitContinuation(wifi, intent, true, 0L, {}) { true })
        assertNotNull(intent.press(3))
        assertNull(pick.reconnectBudget(reset, 100, true, intent))
        intent.request(false)
        assertNull(pick.reconnectBudget(reset, 100, true, intent))
    }

    @Test fun manualNavigationSharesOneReconnectAcrossSkippedRows() = runBlocking {
        val reset = IllegalStateException("模拟响应前中断", ApiException.PlaybackConnectionInterrupted())
        val command = continuation.copy(automatic = false, manualSelection = true)
        val retry = CandidateLoad(command.copy(onlineOnly = true), preview = false)
        assertFalse(retry.awaitContinuation(wifi, intent, true, 0L, {}) { false })
        assertEquals(7_500L, command.reconnectBudget(reset, 0, true, intent))
        assertTrue(retry.awaitContinuation(wifi, intent, true, 0L, {}) { true })
        assertNull(command.afterSkip(checkNotNull(queue.at(0))).reconnectBudget(reset, 0, true, intent))
        assertNull(command.confirmedNavigation)
    }

    @Test fun manualSkipBridgesAPausedDeckOnlyWhilePlaybackIsRequested() {
        val calls = mutableListOf<Long>()
        val lease = ContinuationLease({ calls.add(it) }, { calls.add(0L) })
        val skip = continuation.copy(automatic = false, manualSelection = true)
        lease.update(skip.copy(navigation = null), true, intent)
        lease.update(skip, false, intent)
        assertTrue(calls.isEmpty())
        lease.update(skip, true, intent)
        lease.update(skip.copy(onlineOnly = true), true, intent)
        assertEquals(listOf(40_000L), calls)
        intent.request(false)
        lease.update(skip, true, intent)
        lease.close()
        assertEquals(listOf(40_000L, 0L), calls)
    }

    @Test fun aFreshConnectionBelongsOnlyToTheFirstEligibleResumeGrant() {
        val request = active.copy(reopening = true)
        val reset = IllegalStateException("模拟取址连接中断", ApiException.PlaybackConnectionInterrupted())
        assertTrue(grantInterrupted(reset))
        assertEquals(7_500L, request.reconnectBudget(reset, 0, true, intent))
        assertEquals(1L, request.reconnectBudget(reset, 7_499, true, intent))
        assertNull(request.reconnectBudget(reset, 7_500, true, intent))
        assertNull(request.reconnectBudget(reset, -1, true, intent))
        assertNull(request.reconnectBudget(reset, 100, false, intent))
        for (other in listOf(active, continuation, request.copy(recovered = true),
            request.copy(onlineOnly = true), request.copy(automatic = true), request.copy(resume = false),
            request.copy(choice = request.choice.copy(localOnly = true)),
            request.copy(choice = checkNotNull(queue.at(1))))) {
            assertNull(other.reconnectBudget(reset, 100, true, intent))
        }
        for (error in listOf(ApiException.PlaybackUnavailable(), ApiException.Timeout(), ApiException.Network(),
            ApiException.Challenge(), ApiException.RateLimited(), ApiException.Denied(),
            ApiException.SessionExpired(), ApiException.SessionUnconfirmed())) {
            assertNull(request.reconnectBudget(IllegalStateException("模拟取址连接中断", error), 100, true, intent))
        }
        assertNull(request.reconnectBudget(IllegalStateException("ECONNRESET"), 100, true, intent))
        assertNotNull(intent.press(3))
        assertNull(request.reconnectBudget(reset, 100, true, intent))
        intent.request(false)
        assertNull(request.reconnectBudget(reset, 100, true, intent))
    }

    @Test fun onlyUnambiguousTransportFailuresAreRecoverable() {
        assertTrue(streamInterrupted(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertTrue(streamInterrupted(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        for (code in listOf(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_DECODING_FAILED, PlaybackException.ERROR_CODE_TIMEOUT)) {
            assertFalse(streamInterrupted(code))
        }
        assertTrue(grantInterrupted(IllegalStateException("测试", ApiException.Timeout())))
        assertTrue(grantInterrupted(IllegalStateException("测试", ApiException.PlaybackUnavailable())))
        assertFalse(grantInterrupted(ApiException.PlaybackUnavailable()))
        for (cause in listOf(ApiException.Denied(), ApiException.Network(), ApiException.Challenge(),
            ApiException.RateLimited(), ApiException.InvalidInput(), ApiException.InvalidResponse(),
            ApiException.SessionExpired(), ApiException.SessionUnconfirmed())) {
            assertFalse(grantInterrupted(IllegalStateException("连接超时", cause)))
        }
        assertFalse(grantInterrupted(PreviewOnlySource()))
    }

    @Test fun onlyTransientGatewayResponsesWithoutHoldsCanRenewTheSameRecording() {
        for (status in listOf(408, 502, 503, 504)) {
            assertTrue(temporaryMediaFailure(status, setOf(null, "content-type")))
            assertFalse(missingMedia(status, emptySet()))
            for (header in listOf("Retry-after", "SSA-code", "WWW-AUTHENTICATE", "proxy-Authenticate")) {
                assertFalse(temporaryMediaFailure(status, setOf(null, header)))
            }
        }
        for (status in listOf(200, 301, 400, 401, 403, 404, 407, 410, 416, 429, 500, 501, 505)) {
            assertFalse(temporaryMediaFailure(status, emptySet()))
        }
    }

    @Test fun automaticReplaysCanRenewOnceWithoutNavigatingOrConsumingAnInsertion() {
        for (base in listOf(queue.withMode(PlayMode.SINGLE), PlayQueue(listOf(current), 0))) {
            val replay = checkNotNull(base.replayRequest(automatic = true))
            val repair = checkNotNull(replay.repair())
            assertTrue(repair.automatic && repair.onlineOnly && repair.recovered)
            assertSame(replay.choice, repair.choice)
            assertEquals(0L, repair.replayAt)
            assertNull(repair.navigation)
            assertNull(repair.confirmedNavigation)
            assertNull(repair.repair())
            assertNull(repair.afterTrackFailure(ShuffleVotes(), intent))
            assertEquals(base, repair.choice.confirm())
            assertNull(replay.repair(matched = true))
            assertNull(replay.repair(sameQuality = false))
            assertNull(checkNotNull(base.replayRequest(at = 1_500)).repair())
        }
        intent.request(false)
        assertNull(checkNotNull(queue.replayRequest(automatic = true)).repair())
    }

    @Test fun promotionCanRecoverOnceWithoutConsumingAnInsertionOrLosingItsBudget() {
        val preview = CandidateLoad(continuation.copy(navigation = null), preview = true)
        assertTrue(preview.sourceReady(preview))
        assertNull(preview.request.repair())
        preview.promote(continuation)
        val fresh = checkNotNull(preview.request.repair())
        assertTrue(fresh.onlineOnly && fresh.recovered && fresh.automatic)
        assertSame(continuation.choice, fresh.choice)
        assertSame(continuation.navigation, fresh.navigation)
        assertEquals(.7, checkNotNull(fresh.signal), .0001)
        assertEquals(listOf(1), queue.priority)
        val attempt = CandidateLoad(fresh, preview = false)
        assertFalse(preview.sourceReady(attempt))
        assertTrue(attempt.sourceReady(attempt))
        assertNull(attempt.request.repair())
        val played = fresh.choice.confirm()
        assertEquals(next, played.current)
        assertTrue(played.priority.isEmpty())
    }

    @Test fun skippingAnUnplayableRefreshedRowDoesNotSpendItsSuccessorsPlaybackBudget() {
        val third = Track("kg::7:1", "丙", audioId = "7", albumId = "1")
        val rows = PlayQueue(listOf(current, next, third), index = 0)
        val proposed = continuation.copy(choice = checkNotNull(rows.navigate(1, auto = true)))
        val refreshed = checkNotNull(proposed.repair())
        assertNull(proposed.repair())
        val attempts = checkNotNull(refreshed.navigation)
        val following = checkNotNull(attempts.next(refreshed.choice, ShuffleVotes(), trackFailure = true,
            wantsPlay = true, interrupted = false, automatic = true))
        val skipped = refreshed.afterSkip(following)
        assertSame(third, skipped.choice.track)
        assertSame(attempts, skipped.navigation)
        assertFalse(skipped.recovered || skipped.onlineOnly)
        assertNull(skipped.repair()) // still part of the same navigation
        val confirmed = skipped.choice.confirm()
        val nowPlaying = PlaybackService.Request(checkNotNull(confirmed.at(confirmed.index)), resume = true)
        assertNotNull(nowPlaying.repair(confirmed = true))
    }

    @Test fun ordinaryContinuationDoesNotRequirePreloadingAndCannotBecomeAQualityChange() {
        val disabled = PreloadPolicy(enabled = false)
        assertNull(PreloadTurn().select(queue, ShuffleVotes(), disabled, PreloadConditions(Network.UNMETERED)))
        val recovery = checkNotNull(active.repair(confirmed = true))
        assertTrue(recovery.resume && recovery.recovered && recovery.onlineOnly)
        assertSame(current, recovery.choice.track)
        assertNull(recovery.repair(confirmed = true))
        assertNull(active.repair()) // unconfirmed quality change
        assertNull(continuation.copy(automatic = false).repair())
        assertNull(continuation.copy(navigation = null).repair()) // user retry
        assertNull(continuation.repair(sameQuality = false))
        assertNull(active.repair(confirmed = true, sameQuality = false))
        assertNotNull(continuation.repair())
    }

    @Test fun noRepairForLocalSourcesPausedSessionsOrLostRoutes() {
        val local = Track("local:1", "本地", uri = "content://media/external/audio/media/1")
        val files = PlayQueue(listOf(current, local), 0)
        assertNull(continuation.copy(choice = checkNotNull(files.navigate(1, auto = true))).repair())
        assertNull(continuation.copy(choice = continuation.choice.copy(localOnly = true)).repair())
        assertNull(continuation.repair(matched = true))
        assertNull(active.repair(confirmed = true, matched = true))
        assertNull(continuation.repair(route = PreloadRoute<Int>(reportsBlocked = true)))
        assertNotNull(intent.press(3))
        assertNull(continuation.repair())
        intent.cancelTap()
        assertTrue(intent.interrupt())
        assertNull(active.repair(confirmed = true))
        assertNull(continuation.repair())
        intent.request(false)
        assertFalse(intent.regain())
        assertNull(continuation.repair())
        assertNull(active.repair(confirmed = true))
        intent.request(true)
        assertNotNull(continuation.repair())
    }

    @Test fun handoffOnlyBridgesACurrentAudibleRequestAndNeverExtendsTheWatchdog() {
        val calls = mutableListOf<Long>()
        val lease = ContinuationLease({ calls.add(it) }, { calls.add(0L) })
        lease.update(null, true, intent)
        lease.update(active, true, intent)
        lease.update(continuation, false, intent)
        assertTrue(calls.isEmpty())
        lease.update(continuation, true, intent)
        lease.update(continuation.copy(recovered = true), true, intent)
        assertEquals(listOf(40_000L), calls)
        lease.update(null, false, intent)
        lease.close()
        assertEquals(listOf(40_000L, 0L), calls)
        val repair = checkNotNull(active.repair(confirmed = true))
        lease.update(repair, true, intent)
        intent.interrupt()
        lease.update(repair, true, intent)
        assertEquals(listOf(40_000L, 0L, 40_000L, 0L), calls)
        assertTrue(intent.regain())
        lease.update(repair, true, intent)
        intent.request(false)
        lease.update(repair, true, intent)
        lease.update(continuation, true, intent)
        assertEquals(listOf(40_000L, 0L, 40_000L, 0L, 40_000L, 0L), calls)
        intent.request(true)
        lease.update(continuation, true, intent)
        lease.close()
        lease.close()
        assertEquals(listOf(40_000L, 0L, 40_000L, 0L, 40_000L, 0L, 40_000L, 0L), calls)
    }
}
