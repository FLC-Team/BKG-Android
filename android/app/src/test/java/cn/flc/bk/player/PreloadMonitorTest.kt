package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PreloadMonitorTest {
    private val local = Track("local:1", "本机", uri = "content://media/external/audio/media/1")
    private val online = Track("kg:1", "曲库", audioId = "1")
    private val drive = local.copy(uri = "content://test.drive/document/1")
    private val policy = PreloadPolicy()
    private val wifi = PreloadConditions(Network.UNMETERED)
    private val mobile = PreloadConditions(Network.METERED)
    private val low = wifi.copy(lowPower = true)

    @Test fun aReplacementCannotBorrowTheOldRoutesAccessOrCapabilities() {
        val route = PreloadRoute<Int>(reportsBlocked = true)
        route.available(1)
        route.capabilities(1, true, true, false, false)
        assertEquals(Network.OFFLINE, route.usable)
        route.access(1, false)
        assertEquals(Network.UNMETERED, route.usable)
        route.available(2)
        route.access(2, false)
        route.capabilities(1, true, true, false, false)
        assertEquals(Network.OFFLINE, route.usable)
        route.capabilities(2, true, false, false, false)
        route.access(1, true)
        route.lost(1)
        assertEquals(Network.METERED, route.usable)
        route.access(2, true)
        route.capabilities(2, true, true, false, false)
        assertEquals(Network.OFFLINE, route.usable)
        route.access(2, false)
        assertEquals(Network.UNMETERED, route.usable)
        route.lost(2)
        route.access(2, false)
        route.capabilities(2, true, true, false, false)
        assertEquals(Network.OFFLINE, route.usable)
    }

    @Test fun oldDevicesUseCapabilitiesAndDegradedRoutesStopRemoteReadsEvenWithCellularConsent() {
        val route = PreloadRoute<Int>(reportsBlocked = false)
        route.available(1)
        route.capabilities(1, true, false, false, false)
        assertEquals(Network.METERED, route.usable)
        val cellular = policy.copy(unmeteredOnly = false)
        for ((validated, suspended, congested) in listOf(
            Triple(false, false, false), Triple(true, true, false), Triple(true, false, true)
        )) {
            route.capabilities(1, validated, true, suspended, congested)
            val conditions = PreloadConditions(route.usable)
            assertFalse(cellular.allowsNetwork(conditions))
            assertFalse(cellular.allows(drive, conditions))
            assertTrue(cellular.allows(local, conditions))
            route.capabilities(1, true, true, false, false)
            assertEquals(Network.UNMETERED, route.usable)
        }
    }

    @Test fun systemLowBatteryHysteresisOverridesRawLevelAndOldScalesNeverOverflow() {
        assertTrue(batteryLow(true, 19, 100))
        assertFalse(batteryLow(false, 12, 100))
        assertFalse(batteryLow(null, -1, 100))
        assertFalse(batteryLow(null, 0, 0))
        assertTrue(batteryLow(null, 3, 20))
        assertFalse(batteryLow(null, 4, 20))
        assertFalse(batteryLow(null, Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test fun localAndNetworkIndicatorsFollowTheSamePoliciesAsAudio() {
        for (enabled in listOf(true, false)) for (save in listOf(true, false)) for (limited in listOf(true, false)) {
            val policy = PreloadPolicy(enabled, limited, save)
            for (state in listOf(wifi, mobile, low, mobile.copy(lowPower = true), PreloadConditions())) {
                assertEquals(policy.allowsLocal(state), policy.allows(local, state))
                for (song in listOf(online, drive, local.copy(uri = "media/file"))) {
                    assertEquals(policy.allowsNetwork(state), policy.allows(song, state))
                }
            }
        }
    }

    @Test fun aStrictListenReservesOnlyDeviceAudioEvenOnAnUnrestrictedRoute() {
        val unrestricted = policy.copy(unmeteredOnly = false)
        for (track in listOf(online, drive, local)) {
            val queue = PlayQueue(listOf(online.copy(id = "kg:2"), track), 0, localOnly = true).enqueue(track)
            val votes = ShuffleVotes()
            for (state in listOf(wifi, mobile, PreloadConditions())) {
                val preview = state.forPreview(queue)
                assertFalse(unrestricted.allowsNetwork(preview))
                val choice = PreloadTurn().select(queue, votes, unrestricted, preview)
                if (track == local) assertEquals(track, choice?.track) else assertNull(choice)
                assertEquals(listOf(1), queue.priority)
            }
            val next = queue.navigate(1, auto = true)!!.confirm()
            assertFalse(next.localOnly)
            assertSame(wifi, wifi.forPreview(next))
            assertTrue(unrestricted.allowsNetwork(mobile.forPreview(next)))
        }
    }

    @Test fun aStrictListenCanVerifyOneHintAfterPowerRecoversWithoutAuthorizingFallback() {
        val queue = PlayQueue(listOf(local, online), 0, localOnly = true).enqueue(online)
        val votes = ShuffleVotes()
        val turn = PreloadTurn()
        val disabled = policy.copy(enabled = false)
        assertNull(turn.select(queue, votes, disabled, wifi.forPreview(queue)) { true })
        turn.reconsider(policy, low.forPreview(queue))
        assertNull(turn.select(queue, votes, policy, low.forPreview(queue)) { true })
        val preview = wifi.forPreview(queue)
        turn.reconsider(policy, preview)
        val choice = checkNotNull(turn.select(queue, votes, policy, preview) { it == online })
        assertFalse(choice.localOnly)
        assertFalse(policy.allowsNetwork(preview))
        turn.reconsider(policy, preview)
        assertNull(turn.select(queue, votes, policy, preview) { true })
        assertEquals(listOf(1), queue.priority)
        assertTrue(choice.confirm().priority.isEmpty())
    }

    @Test fun aVetoCanReopenButAnActualFailureCannotRetryOnAnUnrelatedEvent() {
        val votes = ShuffleVotes()
        val queue = PlayQueue(listOf(local, online), 0).withMode(PlayMode.SHUFFLE).enqueue(online)
        val reserved = votes.reserve(queue)
        val turn = PreloadTurn()
        fun attempt(conditions: PreloadConditions): Choice? {
            turn.reconsider(policy, conditions)
            return turn.select(queue, votes, policy, conditions)
        }
        assertNull(attempt(mobile))
        assertNull(attempt(low))
        assertSame(reserved, attempt(wifi))
        // A revocation while in flight cancels the request but preserves the draw.
        turn.defer(online)
        assertNull(attempt(low))
        assertSame(reserved, attempt(wifi))
        // A decoder failure is not a policy cancellation.
        for (conditions in listOf(wifi, low, mobile, PreloadConditions(), wifi)) assertNull(attempt(conditions))
        assertEquals(listOf(1), queue.priority)
        assertEquals(local, queue.current)
        turn.reset()
        assertSame(reserved, attempt(wifi))
    }

    @Test fun bufferingBeforeRouteLossCannotResumeEarlyOrStarveTheRestoredRoute() {
        for (bufferingFirst in listOf(true, false)) {
            val queue = PlayQueue(listOf(local, online), 0)
            val votes = ShuffleVotes()
            val turn = PreloadTurn()
            assertEquals(online, turn.select(queue, votes, policy, wifi)?.track)
            // Network-first cancels the preview in optionsChanged. Buffering-first defers it
            // before the app learns about a switch. Both must rearm on the same recovery.
            turn.defer(online, buffering = bufferingFirst)
            if (bufferingFirst) {
                for (state in listOf(wifi, low, wifi)) {
                    turn.reconsider(policy, state)
                    assertNull(turn.select(queue, votes, policy, state))
                }
            }
            turn.reconsider(policy, PreloadConditions())
            turn.reconsider(policy, mobile)
            assertNull(turn.select(queue, votes, policy, mobile))
            turn.reconsider(policy, wifi)
            assertEquals(online, turn.select(queue, votes, policy, wifi)?.track)
            assertNull(turn.select(queue, votes, policy, wifi))
        }
    }

    @Test fun aRelinkedRemoteProviderWaitsForPermissionInsteadOfRepeatedLocalLookups() {
        val queue = PlayQueue(listOf(online, local), 0)
        val turn = PreloadTurn()
        val votes = ShuffleVotes()
        assertEquals(local, turn.select(queue, votes, policy, mobile)?.track)
        turn.defer(drive)
        repeat(3) {
            turn.reconsider(policy, mobile)
            assertNull(turn.select(queue, votes, policy, mobile))
        }
        val cellular = policy.copy(unmeteredOnly = false)
        turn.reconsider(cellular, mobile)
        assertEquals(local, turn.select(queue, votes, cellular, mobile)?.track)
    }
}
