package cn.flc.bk.player

import android.app.Application
import android.net.ConnectivityManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException

/** Only the routes, source origin and failures are synthetic. The clock, service and
 * decoders advance normally in the background on the verified silent WAV.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class RepeatedHandoverDeviceTest {
    private val timeoutCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
    private enum class Outcome { STABLE, RESET, PAUSE_AFTER_RESET }

    private suspend fun await(label: String, predicate: (PlaybackState) -> Boolean) =
        withTimeoutOrNull(8_000) { Playback.state.first(predicate) } ?: run {
            val s = Playback.state.value
            error("$label position=${s.positionMs} stage=${s.loadStage} playing=${s.playing} " +
                "requested=${s.playWhenReady} local=${s.localMatch} failed=${s.failed != null}")
        }

    private fun owner(): PlaybackService {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService).also { check(Playback.isCurrent(it)) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun offlineRoute(): PreloadRoute<Any> {
        val monitor = PlaybackService::class.java.getDeclaredField("monitor")
            .apply { isAccessible = true }.get(owner()) as PreloadMonitor
        return (checkNotNull(monitor.playbackRoute) as PreloadRoute<Any>).also {
            check(!it.allowsPlayback(false))
        }
    }

    private fun PlaybackService.deck() = PlaybackService::class.java.getDeclaredField("active")
        .apply { isAccessible = true }.get(this) as ExoPlayer

    /** Change only the confirmed source flag, before the stable interval starts.
     * Never modify a position, recovery counter, listening timestamp or focus state.
     */
    private fun PlaybackService.asStream(file: String): ExoPlayer {
        val player = deck()
        check(Playback.isCurrent(this) && player.isPlaying && Playback.state.value.localMatch)
        check(player.currentMediaItem?.localConfiguration?.uri?.toString() == file)
        PlaybackService::class.java.getDeclaredField("localMatch")
            .apply { isAccessible = true }.setBoolean(this, false)
        return player
    }

    private fun interrupt(player: ExoPlayer) {
        check(player.isPlaying && !PlaybackDisplay.visible.value)
        player.createMessage { _, _ ->
            throw ExoPlaybackException.createForSource(IOException("synthetic handover"), timeoutCode)
        }.send()
    }

    @Test fun stablePlaybackPermitsAnotherHandoverButAnImmediateThirdFailureStops() =
        exercise(Outcome.STABLE)

    @Test fun resetRepairGrantReconnectsOnceOnVerifiedThirdRoute() = exercise(Outcome.RESET)

    @Test fun pauseDuringResetRepairRejectsLateThirdRoute() = exercise(Outcome.PAUSE_AFTER_RESET)

    private fun exercise(outcome: Outcome) {
        SilentPair.requireEmulator()
        val reset = outcome != Outcome.STABLE
        val cancel = outcome == Outcome.PAUSE_AFTER_RESET
        val screenOff = reset && SilentPair.screenFixture == "system-sleep"
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        fun requireOffline() {
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
        }
        requireOffline()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking(Dispatchers.Main) {
                val initial = await("restore silent pair") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                val file = checkNotNull(initial.current?.uri)
                val song = Track("kg::999999999997:1", "连续切换测试", audioId = "999999999997",
                    albumId = "1", durationMs = 90_000)
                val queue = listOf(song) + initial.queue
                val upcoming = listOf(queue.last())
                val quality = Playback.quality.value
                val grants = AtomicInteger()
                val a = Any()
                val b = Any()
                val c = Any()
                val sentOnB = CompletableDeferred<Long>()
                val dropConnection = CompletableDeferred<Unit>()
                var observed: PreloadRoute<Any>? = null
                var allowed = 1
                try {
                    Playback.initialize(app) { target, requested, fresh ->
                        val count = grants.incrementAndGet()
                        requireOffline()
                        check(count == allowed && count <= 3)
                        check(fresh == (reset && count == 3))
                        check(target == song && requested == quality && session.isCurrentSession())
                        if (count == 1) {
                            val route = offlineRoute()
                            observed = route
                            route.available(a)
                            route.access(a, denied = false)
                            route.capabilities(a, online = true, unmetered = true, suspended = false, congested = false)
                        }
                        check(observed?.allowsPlayback(true) == true)
                        if (reset && count == 2) {
                            check(observed?.validatedRoute == b && !PlaybackDisplay.visible.value)
                            sentOnB.complete(SystemClock.elapsedRealtime())
                            dropConnection.await()
                            throw IllegalStateException("模拟恢复音源连接中断",
                                ApiException.PlaybackConnectionInterrupted())
                        }
                        if (reset && count == 3) {
                            check(!cancel && observed?.validatedRoute == c)
                            check(SystemClock.elapsedRealtime() - sentOnB.await() in 0L until 7_500L)
                        }
                        PlaybackSource(file, localMatch = true)
                    }
                    Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                    Playback.playAll(queue)
                    await("initial decoder") { it.current == song && it.playing && it.localMatch }
                    val service = owner()
                    val route = checkNotNull(observed)
                    val first = service.asStream(file)
                    Playback.enqueueNext(upcoming)
                    Playback.seek(8_000)
                    val baseline = await("stream A") {
                        it.playing && !it.localMatch && it.current == song && it.positionMs >= 8_350 &&
                            it.upcoming == upcoming && it.pending == null
                    }
                    fun sameTurn(s: PlaybackState) = s.current == song && s.currentIndex == 0 && s.queue == queue &&
                        s.upcoming == upcoming && s.playbackTurn == baseline.playbackTurn &&
                        s.seekRevision == baseline.seekRevision && s.queueRevision == baseline.queueRevision &&
                        !s.localOnly && s.mode == baseline.mode
                    withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    if (screenOff) SilentPair.setAsleep(app, true)

                    // A failed grant on B is still part of A's first repair. Its
                    // clock must not reset when the same network revalidates.
                    suspend fun handover(player: ExoPlayer, old: Any, next: Any, previousCalls: Int): ExoPlayer? {
                        requireOffline()
                        check(service.deck() === player && route.allowsPlayback(true))
                        assertEquals(previousCalls, grants.get())
                        val position = player.currentPosition
                        val sent = SystemClock.elapsedRealtime()
                        route.lost(old)
                        interrupt(player)
                        val pending = await("wait after grant $previousCalls") {
                            it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null
                        }
                        assertEquals(timeoutCode, player.playerError?.errorCode)
                        fun waiting(s: PlaybackState) = sameTurn(s) && s.pending == song &&
                            s.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK && !s.playing &&
                            s.playWhenReady && s.failed == null && !s.localMatch && s.positionMs == pending.positionMs
                        assertTrue("Expected network wait after grant $previousCalls", waiting(pending))
                        val delayMs = SystemClock.elapsedRealtime() - sent
                        assertTrue(pending.positionMs in (position - 200)..(position + delayMs + 500))
                        route.available(next)
                        route.access(next, denied = false)
                        check(!route.allowsPlayback(false))
                        assertNull("Unverified route resumed playback", withTimeoutOrNull(450) {
                            Playback.state.first { !waiting(it) }
                        })
                        assertEquals("Premature grant", previousCalls, grants.get())
                        var start = SystemClock.elapsedRealtime()
                        allowed = previousCalls + 1
                        route.capabilities(next, online = true, unmetered = true, suspended = false, congested = false)
                        if (reset) {
                            withTimeout(3_000) { sentOnB.await() }
                            assertEquals(2, grants.get())
                            route.lost(b)
                            dropConnection.complete(Unit)
                            val retry = await("replacement route after grant reset") {
                                it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null || it.playing
                            }
                            assertTrue("Reset abandoned the original occurrence", waiting(retry))
                            suspend fun stillWaiting(label: String) {
                                assertNull(label, withTimeoutOrNull(500) {
                                    Playback.state.first { !waiting(it) }
                                })
                                assertTrue(service.deck() === first && Playback.isCurrent(service))
                                assertEquals(label, 2, grants.get())
                            }
                            route.available(b)
                            route.access(b, denied = false)
                            route.capabilities(b, true, true, false, false)
                            check(route.validatedRoute == b)
                            stillWaiting("Revalidating B must not authorize a fresh connection")
                            route.lost(b)
                            route.available(c)
                            route.access(c, denied = false)
                            check(!route.allowsPlayback(false))
                            stillWaiting("C is not validated yet")
                            if (cancel) {
                                if (screenOff) SilentPair.systemHeadset(app) else Playback.toggle()
                                val paused = await("pause while waiting for C") { !it.playWhenReady }
                                fun quiet(s: PlaybackState) = s.queue == queue && s.current == song &&
                                    s.currentIndex == baseline.currentIndex && s.upcoming == upcoming &&
                                    s.positionMs == pending.positionMs && !s.playing && !s.playWhenReady &&
                                    !s.interrupted && s.pending == null && s.loadStage == null && s.failed == null
                                assertTrue(sameTurn(paused) && quiet(paused))
                                route.capabilities(c, true, true, false, false)
                                check(route.validatedRoute == c)
                                // The idle service can retire, but late validation
                                // must not start a decoder or issue the fresh grant.
                                assertNull("Late route overrode pause", withTimeoutOrNull(1_300) {
                                    Playback.state.first { !quiet(it) }
                                })
                                assertEquals(2, grants.get())
                                return null
                            }
                            allowed = 3
                            start = SystemClock.elapsedRealtime()
                            route.capabilities(c, true, true, false, false)
                            check(route.validatedRoute == c)
                        }
                        val resumed = await("resume on grant $allowed") { it.playing || it.failed != null }
                        assertTrue(sameTurn(resumed) && resumed.playing && resumed.playWhenReady &&
                            resumed.pending == null && resumed.failed == null && resumed.loadStage == null)
                        val elapsed = SystemClock.elapsedRealtime() - start
                        assertTrue(resumed.positionMs in (pending.positionMs - 200)..(pending.positionMs + elapsed + 500))
                        assertEquals(allowed, grants.get())
                        assertEquals(quality, Playback.quality.value)
                        return service.asStream(file).also { assertNotSame(player, it) }
                    }

                    val second = handover(first, a, b, previousCalls = 1)
                    if (screenOff) assertFalse(app.getSystemService(PowerManager::class.java)!!.isInteractive)
                    if (cancel) {
                        assertNull(second)
                    } else if (reset) {
                        val current = checkNotNull(second)
                        val position = current.currentPosition
                        val advanced = await("C advances at the saved checkpoint") {
                            it.positionMs >= position + 350 || !it.playing
                        }
                        assertTrue(sameTurn(advanced) && advanced.playing && advanced.playWhenReady &&
                            !advanced.localMatch && advanced.pending == null && advanced.failed == null)
                        assertNull("Fresh grant was repeated or a different decoder took over", withTimeoutOrNull(1_100) {
                            Playback.state.first {
                                !sameTurn(it) || !it.playing || !it.playWhenReady || it.pending != null ||
                                    it.failed != null || it.positionMs < advanced.positionMs || service.deck() !== current
                            }
                        })
                        assertEquals(3, grants.get())
                    } else {
                        checkNotNull(second)
                        await("stream B published") { it.playing && !it.localMatch && it.pending == null }
                        val stableAt = SystemClock.elapsedRealtime()
                        val stablePosition = second.currentPosition
                        // Require both clocks to advance without seeking, pausing or swapping decoders.
                        withTimeout(35_000) {
                            Playback.state.first { state ->
                                check(!PlaybackDisplay.visible.value && service.deck() === second && second.isPlaying)
                                check(sameTurn(state) && state.playing && !state.localMatch && state.playWhenReady &&
                                    !state.interrupted && state.failed == null && state.pending == null && grants.get() == 2)
                                SystemClock.elapsedRealtime() - stableAt >= 22_000 &&
                                    second.currentPosition - stablePosition >= 22_000
                            }
                        }
                        val third = checkNotNull(handover(second, b, c, previousCalls = 2))
                        // Leave C fully validated so an accidental fourth grant cannot hide offline.
                        check(route.allowsPlayback(true))
                        interrupt(third)
                        val stopped = await("immediate failure requires manual retry") {
                            it.failed != null || it.pending != null
                        }
                        assertEquals(timeoutCode, third.playerError?.errorCode)
                        assertTrue(sameTurn(stopped) && stopped.failed == song && stopped.pending == null &&
                            !stopped.playing && !stopped.playWhenReady)
                        assertNull("Immediate failure started another recovery", withTimeoutOrNull(1_100) {
                            Playback.state.first { it.playing || it.playWhenReady || it.pending != null }
                        })
                        assertEquals("Extra grant after a rapid failure", 3, grants.get())
                    }
                    assertFalse(PlaybackDisplay.visible.value)
                    requireOffline()
                } finally {
                    dropConnection.complete(Unit)
                    withContext(NonCancellable) {
                        try {
                            for (token in listOf(a, b, c)) observed?.lost(token)
                            if (screenOff) SilentPair.setAsleep(app, false)
                            withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore pair") {
                                    it.playing && it.queue == initial.queue && it.currentIndex == initial.currentIndex &&
                                        it.pending == null && it.upcoming.isEmpty() && !it.localMatch
                                }
                                Playback.toggle()
                                await("restore pause") { !it.playing && !it.playWhenReady }
                                Playback.seek(initial.positionMs)
                                await("restore checkpoint") { it.positionMs == initial.positionMs }
                                delay(350)
                            }
                        } finally {
                            if (session.isCurrentSession()) Playback.exitPlayback()
                            Playback.initialize(app, Catalog::resolve)
                            Catalog.applyPlaybackOptions()
                        }
                    }
                }
                val restored = Playback.state.value
                assertTrue(restored.queue == initial.queue && restored.upcoming == initial.upcoming)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
                assertEquals(if (cancel) 2 else 3, grants.get())
                requireOffline()
            }
        }
    }
}
