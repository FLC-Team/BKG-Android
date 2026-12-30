package cn.flc.bk.player

import android.app.Application
import android.net.ConnectivityManager
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.LocalIndexResult
import cn.flc.bk.MainActivity
import cn.flc.bk.localFingerprint
import cn.flc.bk.mayHaveLocalAudio
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException

/** Promote a suspended preload across a real end of stream. Only the speculative
 * policy and the grant are simulated. The route stays offline throughout.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class UpcomingLocalRecoveryDeviceTest {
    private suspend fun await(label: String, predicate: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(8_000) { Playback.state.first(predicate) } ?: run {
            val s = Playback.state.value
            error("$label index=${s.currentIndex} position=${s.positionMs} stage=${s.loadStage} " +
                "playing=${s.playing} local=${s.localMatch} failed=${s.failed != null}")
        }

    private fun service(): PlaybackService {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService).also { check(Playback.isCurrent(it)) }
    }

    private fun PlaybackService.deck() = PlaybackService::class.java.getDeclaredField("active")
        .apply { isAccessible = true }.get(this) as ExoPlayer

    @Test fun promotedGrantFailureUsesNewLocalMatchAndOnlyConsumesItsOwnTurn() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("indexFixture") == "silent-pair")
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun requireOffline() {
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(manager.activeNetwork == null)
        }
        requireOffline()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking(Dispatchers.Main) {
                val initial = await("restore") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                val index = session.localAudio
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                check(Catalog.db.localIndex("guest").first().isEmpty())
                val files = Catalog.db.localTracks()
                check(files.size == 2 && files.all { row ->
                    initial.queue.any { it.id == row.id && it.uri == row.uri }
                })
                val hash = checkNotNull(app.localFingerprint(files.first())).hash
                val original = checkNotNull(initial.current)
                val following = initial.queue.single { it != original }
                val incoming = Track("kg:$hash:3402:71", "合成待播", durationMs = 90_000,
                    hash = hash, audioId = "3402", albumId = "71")
                val upcoming = listOf(incoming, following)
                val calls = AtomicInteger()
                val started = CompletableDeferred<Pair<PlaybackState, Job>>()
                val failGrant = CompletableDeferred<Unit>()
                check(!mayHaveLocalAudio(incoming) && session.isCurrentSession())
                Playback.initialize(app) { track, _ ->
                    check(calls.incrementAndGet() == 1 && track == incoming && manager.activeNetwork == null)
                    started.complete(Playback.state.value to currentCoroutineContext().job)
                    failGrant.await()
                    throw IllegalStateException("模拟预载取址中断", ApiException.PlaybackUnavailable())
                }
                try {
                    Playback.setOptions(preload = true, smooth = false, saveBattery = false, skipTrailingSilence = false)
                    Playback.playAll(initial.queue, initial.currentIndex)
                    val first = await("first file") { it.playing && it.current == original && it.pending == null }
                    val service = service()
                    val old = service.deck()
                    val monitor = PlaybackService::class.java.getDeclaredField("monitor")
                        .apply { isAccessible = true }.get(service) as PreloadMonitor
                    val route = checkNotNull(monitor.playbackRoute)
                    val field = PreloadMonitor::class.java.getDeclaredField("conditions").apply { isAccessible = true }
                    check(!route.allowsPlayback(false) && monitor.conditions.network == Network.OFFLINE)
                    Playback.enqueueNext(upcoming)
                    val queued = await("priority") { it.upcoming == upcoming && it.playing }
                    withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    fun stillFirst(s: PlaybackState) = s.current == original && s.currentIndex == first.currentIndex &&
                        s.playbackTurn == first.playbackTurn && s.upcoming == upcoming && s.queue == queued.queue &&
                        s.playWhenReady && !s.localMatch && s.failed == null && service.deck() === old
                    val grant = try {
                        field.set(monitor, monitor.conditions.copy(network = Network.UNMETERED))
                        Playback.seek(86_000)
                        val (preview, running) = withTimeout(6_000) { started.await() }
                        assertTrue("grant must start before promotion",
                            stillFirst(preview) && preview.playing && preview.pending == null)
                        val promoted = await("promoted preload") { it.pending == incoming && !it.playing }
                        assertTrue(stillFirst(promoted) && promoted.previewChange == TrackChange.AUTO)
                        assertEquals(Player.STATE_ENDED, old.playbackState)
                        running
                    } finally {
                        field.set(monitor, monitor.conditions.copy(network = Network.OFFLINE))
                    }

                    // Only publish the match after promotion. An earlier update can retire
                    // the speculative request and incorrectly let a fresh selection pass.
                    assertEquals(LocalIndexResult(2, 0), index.update(false) {})
                    withTimeout(5_000) { index.candidates.first { it?.files == 2 && it.recordings == 1 } }
                    val blocked = Playback.state.value
                    assertTrue(stillFirst(blocked) && blocked.pending == incoming && mayHaveLocalAudio(incoming))
                    assertTrue("promotion replaced the suspended grant", grant.isActive)
                    assertEquals(1, calls.get())
                    requireOffline()
                    check(!route.allowsPlayback(true) && session.isCurrentSession())
                    failGrant.complete(Unit)
                    val next = await("offline handoff") { state ->
                        if (state.current == original) {
                            assertTrue("priority consumed before READY", stillFirst(state) && state.pending == incoming)
                            false
                        } else {
                            assertTrue(state.current == incoming && state.pending == null && state.localMatch)
                            assertEquals(Player.STATE_READY, service.deck().playbackState)
                            state.playing
                        }
                    }
                    assertTrue(next.playbackTurn != first.playbackTurn && next.change == TrackChange.AUTO)
                    assertTrue(next.queue == queued.queue && next.upcoming == listOf(following))
                    assertTrue(next.playWhenReady && !next.localOnly && next.error == null && next.failed == null)
                    val active = service.deck()
                    assertTrue(Playback.isCurrent(service) && active !== old)
                    val uri = active.currentMediaItem?.localConfiguration?.uri?.toString()
                    assertTrue(uri != null && initial.queue.any { it.uri == uri })
                    await("successor advances") {
                        it.current == incoming && it.playing && it.localMatch && it.positionMs >= 500L
                    }
                    assertFalse(PlaybackDisplay.visible.value)
                    assertTrue(Playback.events.snapshot().last().let {
                        it.background && it.reason == PlaybackReason.LOCAL_RECOVERED
                    })
                    assertEquals(1, calls.get())
                } finally {
                    withContext(NonCancellable) {
                        try {
                            withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                            if (session.isCurrentSession()) {
                                Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore files") {
                                    it.playing && it.queue == initial.queue && it.current == original &&
                                        it.pending == null && it.upcoming.isEmpty() && !it.localMatch
                                }
                                Playback.toggle()
                                await("pause files") { !it.playing && !it.playWhenReady }
                                Playback.seek(initial.positionMs)
                                await("restore position") { it.positionMs == initial.positionMs }
                                delay(350)
                            }
                        } finally {
                            failGrant.cancel()
                            if (session.isCurrentSession()) Playback.exitPlayback()
                            Playback.initialize(app, Catalog::resolve)
                            Catalog.applyPlaybackOptions()
                            if (session.isCurrentSession()) {
                                index.update(true) {}
                                delay(500)
                            }
                        }
                    }
                }
                val restored = Playback.state.value
                assertTrue(restored.queue == initial.queue && restored.upcoming == initial.upcoming)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive || restored.localOnly)
                assertTrue(files == Catalog.db.localTracks() && Catalog.db.localIndex("guest").first().isEmpty())
                assertEquals(1, calls.get())
                requireOffline()
            }
        }
    }
}
