package cn.flc.bk.player

import android.app.Application
import android.content.pm.ServiceInfo
import android.media.session.MediaController
import android.media.session.PlaybackState as SystemState
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException

/** Exercise the service, its real queue and both decoders. Only the route token and grant
 * response are synthetic. No radio changes or live catalogue requests are needed.
 */
@RunWith(AndroidJUnit4::class)
class ManualGrantDeviceTest {
    @Test fun interruptedManualPickKeepsOriginalUntilSingleFreshGrantSucceeds() = exercise(Case.PICK)
    @Test fun interruptedManualNextCommitsTheInsertOnce() = exercise(Case.NEXT)
    @Test fun secondInterruptionStopsAfterTwoGrantsAndKeepsInsert() = exercise(Case.TWICE)
    @Test fun unavailableManualPickDoesNotRetry() = exercise(Case.UNAVAILABLE)
    @Test fun reselectingOriginalRetiresTheLateManualGrant() = exercise(Case.RESELECT)
    @Test fun pauseWhileManualNextWaitsForNetworkCancelsTheFreshGrant() = exercise(Case.PAUSE)
    @Test fun backgroundSystemNextFromPauseProtectsTheHeldGrant() = exercise(Case.BACKGROUND)
    @Test fun repeatedSystemPlayDoesNotRestartThePausedOriginal() = exercise(Case.REPEAT_PLAY)
    @Test fun systemPauseThenPlayDuringFirstGrantStillWaitsForTheInsert() = exercise(Case.PAUSE_PLAY)

    private enum class Case(val background: Boolean = false) {
        PICK, NEXT, TWICE, UNAVAILABLE, RESELECT, PAUSE, BACKGROUND(true), REPEAT_PLAY(true), PAUSE_PLAY(true)
    }

    private suspend fun await(predicate: (PlaybackState) -> Boolean) =
        withTimeout(10_000) { Playback.state.first(predicate) }

    private fun service(): PlaybackService {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService).also { check(Playback.isCurrent(it)) }
    }

    /** Supply one stable validated route to the current service without enabling real networking. */
    @Suppress("UNCHECKED_CAST")
    private fun fakeRoute(token: Any): PreloadRoute<Any> {
        val service = service()
        val monitor = PlaybackService::class.java.getDeclaredField("monitor")
            .apply { isAccessible = true }.get(service) as PreloadMonitor
        return (checkNotNull(monitor.playbackRoute) as PreloadRoute<Any>).also {
            check(!it.allowsPlayback(false))
            it.available(token)
            it.capabilities(token, online = true, unmetered = true, suspended = false, congested = false)
            it.access(token, denied = false)
            check(it.allowsPlayback(true))
        }
    }

    private fun assertOriginal(
        first: PlaybackState, state: PlaybackState, playing: Boolean = true, requested: Boolean = playing
    ) {
        assertEquals(first.current, state.current)
        assertEquals(first.currentIndex, state.currentIndex)
        assertEquals(first.playbackTurn, state.playbackTurn)
        assertEquals(first.queue, state.queue)
        assertEquals(first.upcoming, state.upcoming)
        assertEquals(playing, state.playing)
        assertEquals(requested, state.playWhenReady)
        assertFalse(state.interrupted)
    }

    /** Check the OS service type, not just the existence of a paused media notification. */
    private fun PlaybackService.foregroundPlayback() = Build.VERSION.SDK_INT >= 29 &&
        (foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) != 0

    private fun PlaybackService.hasFocusRequest(): Boolean {
        val output = PlaybackService::class.java.getDeclaredField("output")
            .apply { isAccessible = true }.get(this) as AudioOutput
        return output.focusRegistered
    }

    /** Inspect only this service's request for the short CPU lease, never device-wide power state. */
    private fun PlaybackService.needsCpuLease(): Boolean {
        val lease = PlaybackService::class.java.getDeclaredField("continuation")
            .apply { isAccessible = true }.get(this) as ContinuationLease
        return ContinuationLease::class.java.getDeclaredField("waiting")
            .apply { isAccessible = true }.getBoolean(lease)
    }

    /** Start with no foreground promotion or retained focus from A. Only our own platform
     * session receives NEXT. No global media key or device-level power control is involved.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun backgroundNext(scenario: ActivityScenario<MainActivity>, first: PlaybackState): MediaController {
        val service = service()
        val controller = MediaController(service, service.sessions.single().platformToken)
        Playback.toggle()
        assertOriginal(first, await { !it.playWhenReady && !it.playing }, playing = false)
        val released = withTimeoutOrNull(8_000) {
            while (controller.playbackState?.state != SystemState.STATE_PAUSED ||
                service.foregroundPlayback() || service.hasFocusRequest()) delay(40)
            true
        }
        assertTrue("paused A did not release foreground and focus", released == true)
        assertFalse(service.needsCpuLease())
        withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
        withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
        assertOriginal(first, Playback.state.value, playing = false)
        assertFalse(service.foregroundPlayback() || service.hasFocusRequest())
        controller.transportControls.skipToNext()
        return controller
    }

    /** Like SilentPair.systemHeadset, let Android route the event, but send explicit PLAY
     * rather than a toggle. Only the sole BK session on the opted-in guest is eligible.
     */
    private suspend fun systemPlay(app: Application) = withContext(Dispatchers.IO) {
        SilentPair.requireEmulator()
        check(SilentPair.screenFixture == "system-sleep" && Catalog.owner == "guest")
        check(checkNotNull(app.getSystemService(ConnectivityManager::class.java)).activeNetwork == null)
        val power = checkNotNull(app.getSystemService(PowerManager::class.java))
        check(!power.isInteractive)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val status = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("dumpsys media_session"))
            .bufferedReader().use { it.readText() }
        check("Sessions Stack - have 1 sessions:" in status) { "Expected a single guest media session" }
        check("Media button session is ${app.packageName}/" in status) { "BK no longer owns media keys" }
        check(!power.isInteractive)
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("cmd media_session dispatch play"))
            .use { it.readBytes() }
        Unit
    }

    /** PLAY refers to the pending insert, even though the platform still advertises paused A.
     * PAUSE and PLAY must be individually observed before allowing a first grant to finish.
     */
    private suspend fun playPending(
        controller: MediaController, held: PlaybackState, pauseFirst: Boolean, sleepingApp: Application?
    ) {
        val controls = controller.transportControls
        if (pauseFirst) {
            controls.pause()
            val paused = await { !it.playWhenReady || it.pending != held.pending || it.playing }
            assertOriginal(held, paused, playing = false)
            assertEquals(held.pending, paused.pending)
            assertNull(paused.failed)
            assertFalse(service().hasFocusRequest() || service().needsCpuLease())
        }
        if (sleepingApp == null) controls.play() else systemPlay(sleepingApp)
        if (pauseFirst) {
            val resumed = await { it.playWhenReady || it.pending != held.pending || it.playing }
            assertOriginal(held, resumed, playing = false, requested = true)
            assertEquals(held.pending, resumed.pending)
            // The first false -> true transition proves Android delivered PLAY to BK.
            // Repeat it while the same grant is still held to exercise idempotence.
            if (sleepingApp != null) systemPlay(sleepingApp)
        }
        val stale = withTimeoutOrNull(850) {
            Playback.state.first {
                it.playing || !it.playWhenReady || it.interrupted || it.pending != held.pending ||
                    it.playbackTurn != held.playbackTurn || it.failed != null
            }
        }
        assertTrue("PLAY before the held grant returned: playing=${stale?.playing}, " +
            "requested=${stale?.playWhenReady}, retained=${stale?.pending == held.pending}", stale == null)
        val waiting = Playback.state.value
        assertOriginal(held, waiting, playing = false, requested = true)
        assertTrue(waiting.positionMs in held.positionMs - 100L..held.positionMs + 100L)
        assertFalse("PLAY took focus for the old decoder", service().hasFocusRequest())
        assertTrue(service().foregroundPlayback() && service().needsCpuLease())
    }

    /** Hold a grant while A advances or remains explicitly paused. Assert in the test coroutine
     * so checking a baseline APK that does not retry cannot crash the playback service.
     */
    private fun exercise(case: Case) {
        if (case.background) assumeTrue(Build.VERSION.SDK_INT >= 35)
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        assumeTrue("requires an offline silent-pair emulator", manager.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking(Dispatchers.Main) {
                val initial = await { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val silent = checkNotNull(initial.queue.single { it != original }.uri)
                val song = Track("kg::999999999999:1", "手动取址验证", albumId = "1", audioId = "999999999999")
                val insert = case == Case.NEXT || case == Case.TWICE || case == Case.PAUSE || case.background
                val upcoming = if (insert) listOf(song) else emptyList()
                val calls = CopyOnWriteArrayList<Boolean>()
                val heldAttempt = if (case == Case.PAUSE_PLAY) 1 else 2
                val release = CompletableDeferred<Unit>()
                val returned = CompletableDeferred<Unit>()
                val screenOff = case == Case.REPEAT_PLAY && SilentPair.screenFixture == "system-sleep"
                var wakeOnExit = false
                var token = Any()
                var route: PreloadRoute<Any>? = null
                try {
                    Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                    val quality = Playback.quality.value
                    Playback.initialize(app) { target, requested, fresh ->
                        check(manager.activeNetwork == null && Catalog.owner == "guest")
                        check(target == song && requested == quality)
                        if (case != Case.PAUSE || calls.isEmpty()) check(route?.validatedRoute === token)
                        calls.add(fresh)
                        when {
                            calls.size == 1 && heldAttempt == 2 -> {
                                if (case == Case.PAUSE) {
                                    withContext(Dispatchers.Main.immediate) { checkNotNull(route).lost(token) }
                                }
                                val cause = if (case == Case.UNAVAILABLE) ApiException.PlaybackUnavailable()
                                    else ApiException.PlaybackConnectionInterrupted()
                                throw IllegalStateException("模拟首次手动取址失败", cause)
                            }
                            calls.size == heldAttempt -> {
                                // A response already being delivered may outlive cancellation.
                                withContext(NonCancellable) { release.await() }
                                returned.complete(Unit)
                                if (case == Case.TWICE) throw IllegalStateException("模拟第二次连接中断",
                                    ApiException.PlaybackConnectionInterrupted())
                                PlaybackSource(silent, localMatch = true)
                            }
                            else -> error("unexpected extra grant")
                        }
                    }
                    Playback.playAt(initial.currentIndex)
                    await { it.playing && it.current == original }
                    Playback.seek(2_000)
                    route = fakeRoute(token)
                    if (insert) Playback.enqueueNext(song)
                    val first = await {
                        it.current == original && it.playing && it.positionMs in 2_000L..10_000L && it.upcoming == upcoming
                    }
                    val controller = if (case.background) backgroundNext(scenario, first) else null
                    if (controller == null) {
                        if (insert) Playback.next() else Playback.play(song)
                    }
                    if (case == Case.PAUSE) {
                        val waiting = await { it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null }
                        assertOriginal(first, waiting)
                        assertEquals(song, waiting.pending)
                        assertNull(waiting.failed)
                        assertFalse(checkNotNull(route).allowsPlayback(false))
                        assertEquals(listOf(false), calls)
                        Playback.toggle()
                        val paused = await { !it.playWhenReady && !it.playing && it.pending == null }
                        assertOriginal(first, paused, playing = false)
                        assertNull(paused.loadStage)
                        assertNull(paused.failed)
                        // Remove the response gate too, so it cannot mask an erroneous late handoff.
                        release.complete(Unit)
                        token = Any()
                        route = fakeRoute(token)
                        assertNull("network recovery overrode manual pause", withTimeoutOrNull(1_100) {
                            Playback.state.first {
                                it.playing || it.playWhenReady || it.pending != null || it.failed != null ||
                                    it.loadStage != null || it.current != original || it.playbackTurn != first.playbackTurn ||
                                    it.queue != first.queue || it.upcoming != first.upcoming
                            }
                        })
                        val retained = Playback.state.value
                        assertOriginal(first, retained, playing = false)
                        assertTrue(retained.positionMs in paused.positionMs - 100L..paused.positionMs + 100L)
                        assertEquals("pause must revoke the retry", listOf(false), calls)
                        assertNull(manager.activeNetwork)
                        return@runBlocking
                    }
                    val expected = if (case == Case.UNAVAILABLE || heldAttempt == 1) listOf(false) else listOf(false, true)
                    if (case != Case.UNAVAILABLE) {
                        withTimeout(6_000) {
                            while (calls.size < expected.size && Playback.state.value.failed == null) delay(20)
                        }
                        assertEquals("manual grant connection choices", expected, calls)
                        val held = Playback.state.value
                        assertOriginal(first, held, playing = controller == null, requested = true)
                        assertEquals(song, held.pending)
                        assertNull(held.failed)
                        if (controller != null) {
                            assertFalse(PlaybackDisplay.visible.value)
                            assertTrue("pending NEXT needs a foreground media service", service().foregroundPlayback())
                            assertTrue("pending NEXT must request the short CPU lease", service().needsCpuLease())
                            assertFalse("NEXT acquired focus before the grant returned", service().hasFocusRequest())
                            assertNull("the paused decoder resumed while the grant was pending", withTimeoutOrNull(400) {
                                Playback.state.first { it.playing || it.pending != song || !it.playWhenReady }
                            })
                            assertTrue("media service detached while resolving NEXT", service().foregroundPlayback())
                            if (case == Case.REPEAT_PLAY || case == Case.PAUSE_PLAY) {
                                if (screenOff) {
                                    check(checkNotNull(app.getSystemService(PowerManager::class.java)).isInteractive)
                                    wakeOnExit = true
                                    SilentPair.setAsleep(app, true)
                                }
                                playPending(controller, held, pauseFirst = case == Case.PAUSE_PLAY || screenOff,
                                    sleepingApp = app.takeIf { screenOff })
                                assertEquals("PLAY must retain the existing grant", expected, calls)
                            }
                        } else {
                            val advanced = await { it.positionMs > held.positionMs || it.pending != song || !it.playing }
                            assertOriginal(first, advanced)
                            assertEquals(song, advanced.pending)
                            assertTrue(advanced.positionMs > held.positionMs)
                        }
                        if (case == Case.RESELECT) {
                            Playback.playAt(first.currentIndex)
                            assertOriginal(first, await { it.pending == null })
                        }
                        release.complete(Unit)
                        withTimeout(3_000) { returned.await() }
                    }
                    if (case == Case.PICK || case == Case.NEXT || controller != null) {
                        val result = await { it.failed != null || it.current == song && it.playing && it.positionMs > 0 }
                        assertEquals(song, result.current)
                        assertTrue(result.playing && result.playWhenReady && result.localMatch)
                        assertEquals(first.playbackTurn + 1, result.playbackTurn)
                        assertEquals(if (insert) TrackChange.NEXT else TrackChange.SELECT, result.change)
                        assertEquals(if (insert) first.queue else first.queue.toMutableList().apply {
                            add(first.currentIndex + 1, song)
                        }, result.queue)
                        assertTrue(result.upcoming.isEmpty() && result.failed == null && result.pending == null)
                        val advanced = await { it.positionMs > result.positionMs || !it.playing || it.current != song }
                        assertEquals(result.playbackTurn, advanced.playbackTurn)
                        assertTrue(advanced.playing && advanced.positionMs > result.positionMs)
                        if (controller != null) {
                            withTimeout(4_000) {
                                while (controller.playbackState?.state != SystemState.STATE_PLAYING) delay(40)
                            }
                            assertFalse(PlaybackDisplay.visible.value)
                            if (screenOff) assertFalse(checkNotNull(app.getSystemService(PowerManager::class.java)).isInteractive)
                            assertTrue(service().foregroundPlayback() && service().hasFocusRequest())
                            assertFalse("confirmed B kept the short CPU lease", service().needsCpuLease())
                        }
                    } else {
                        val failed = song.takeUnless { case == Case.RESELECT }
                        val retained = await { it.pending == null || it.current != original }
                        assertOriginal(first, retained)
                        assertEquals(failed, retained.failed)
                        assertNull("an obsolete or failed grant retried or replaced A", withTimeoutOrNull(850) {
                            Playback.state.first {
                                it.pending != null || it.failed != failed || it.playbackTurn != first.playbackTurn ||
                                    it.queue != first.queue || it.upcoming != first.upcoming || !it.playing
                            }
                        })
                    }
                    assertEquals(expected, calls)
                    assertNull(manager.activeNetwork)
                } finally {
                    try {
                        if (wakeOnExit) SilentPair.setAsleep(app, false)
                        if (case.background) {
                            withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                        }
                        route?.lost(token)
                        Playback.playAll(initial.queue, initial.currentIndex)
                        release.complete(Unit)
                        if (Playback.state.value.playWhenReady) Playback.toggle()
                        await { it.current == original && !it.playing && it.pending == null && it.queue == initial.queue }
                        Playback.seek(initial.positionMs)
                        await { it.positionMs == initial.positionMs && it.upcoming.isEmpty() && !it.playWhenReady }
                    } finally {
                        release.complete(Unit)
                        Playback.exitPlayback()
                        Playback.initialize(app, Catalog::resolve)
                        Catalog.applyPlaybackOptions()
                    }
                }
            }
        }
    }
}
