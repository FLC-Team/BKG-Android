package cn.flc.bk.player

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaController
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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

/** The offline cases drive the service's route state without touching the radios.
 * Only the separate mobile-to-wifi fixture changes the system default network.
 * Both use the real Media3 service and only the verified silent files.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackHandoverDeviceTest {
    private fun radio(command: String) {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    private suspend fun await(predicate: (PlaybackState) -> Boolean) =
        withTimeout(12_000) { Playback.state.first(predicate) }

    private fun playbackService(): PlaybackService {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService).also { check(Playback.isCurrent(it)) }
    }

    /** Read only our debug app's own fields. Drive the same route state machine as
     * ConnectivityManager on the main looper. Neither fake token leaves this service.
     */
    @Suppress("UNCHECKED_CAST")
    private fun offlineRoute(): PreloadRoute<Any> {
        val service = playbackService()
        val monitor = PlaybackService::class.java.getDeclaredField("monitor")
            .apply { isAccessible = true }.get(service) as PreloadMonitor
        return (checkNotNull(monitor.playbackRoute) as PreloadRoute<Any>).also {
            check(!it.allowsPlayback(false))
        }
    }

    private fun PreloadRoute<Any>.validate(token: Any) {
        available(token)
        capabilities(token, online = true, unmetered = true, suspended = false, congested = false)
        access(token, denied = false)
        check(allowsPlayback(true))
    }

    /** A second focus client, independent of the service's focus listener and without sound. */
    private suspend fun interrupt(app: Application, block: suspend () -> Unit) {
        val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { }
            .build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(request))
            block()
        } finally {
            audio.abandonAudioFocusRequest(request)
        }
    }

    @Test fun routeReturnsBeforeFocusResumesThePendingGrantOnce() = offlineHandover(pause = false)

    @Test fun pauseWhileFocusIsAwayCancelsThePendingGrant() = offlineHandover(pause = true)

    @Test fun validatedRouteSurvivesAnInterruptionLongerThanTheNetworkDeadline() =
        offlineHandover(pause = false, holdMs = 11_500)

    private enum class HandoffCommand { PLAY, SEEK_ZERO }

    @Test fun systemPlayDuringTransientFocusKeepsTheAutomaticHandoff() =
        offlineHandover(pause = false, command = HandoffCommand.PLAY)

    @Test fun explicitSystemSeekToZeroDuringTransientFocusKeepsTheOriginal() =
        offlineHandover(pause = false, command = HandoffCommand.SEEK_ZERO)

    /** Deliberately use the framework controller: only Media3 should decide whether a
     * PLAY on an ended decoder implies a default seek. A real seek remains explicit.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun sendHandoffCommand(app: Application, command: HandoffCommand) {
        withContext(Dispatchers.Main) {
            val token = playbackService().sessions.single().platformToken
            val controls = MediaController(app, token).transportControls
            when (command) {
                HandoffCommand.PLAY -> controls.play()
                HandoffCommand.SEEK_ZERO -> controls.seekTo(0L)
            }
        }
    }

    @Test fun grantFailsBeforeQueuedRouteLossWaitsForTheReplacement() =
        queuedRouteLoss(GrantFailure.UNAVAILABLE)

    @Test fun interruptedGrantUsesFreshConnectionOnReplacement() =
        queuedRouteLoss(GrantFailure.INTERRUPTED)

    @Test fun repeatedInterruptedGrantStopsAndKeepsTheInsert() =
        queuedRouteLoss(GrantFailure.INTERRUPTED_TWICE)

    private enum class GrantFailure { UNAVAILABLE, INTERRUPTED, INTERRUPTED_TWICE }

    /** The failing grant runs on Main.immediate. Queue onLost behind that same call:
     * an inline retry would spend the only recovery before the old route is revoked.
     * Record connection selection here and assert it outside the service coroutine.
     */
    private fun queuedRouteLoss(failure: GrantFailure) {
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        assumeTrue("requires an offline silent-pair emulator", manager.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val silent = checkNotNull(initial.queue.single { it != original }.uri)
                val incoming = Track("kg::999999999999:1", "断流先到", audioId = "999999999999", albumId = "1")
                val main = Handler(Looper.getMainLooper())
                val connections = CopyOnWriteArrayList<Boolean>()
                val callsAtLoss = CompletableDeferred<Int>()
                val secondReset = CompletableDeferred<Unit>()
                val old = Any()
                val replacement = Any()
                var observed: PreloadRoute<Any>? = null
                var validated = false
                try {
                    val first = withContext(Dispatchers.Main) {
                        val quality = Playback.quality.value
                        Playback.initialize(app) { track, target, fresh ->
                            connections.add(fresh)
                            check(track == incoming && target == quality && manager.activeNetwork == null)
                            check(Looper.myLooper() == main.looper)
                            val route = checkNotNull(observed)
                            when (connections.size) {
                                1 -> {
                                    check(route.allowsPlayback(true))
                                    check(main.post {
                                        val count = connections.size
                                        route.lost(old)
                                        callsAtLoss.complete(count)
                                    })
                                    val cause = if (failure == GrantFailure.UNAVAILABLE) ApiException.PlaybackUnavailable()
                                        else ApiException.PlaybackConnectionInterrupted()
                                    throw IllegalStateException("模拟取址中断", cause)
                                }
                                2 -> {
                                    check(validated && route.allowsPlayback(true))
                                    if (failure == GrantFailure.INTERRUPTED_TWICE) {
                                        secondReset.complete(Unit)
                                        throw IllegalStateException("模拟新连接在响应前再次断开",
                                            ApiException.PlaybackConnectionInterrupted())
                                    }
                                    PlaybackSource(silent, localMatch = true)
                                }
                                else -> error("unexpected extra grant")
                            }
                        }
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                        await { it.playing && it.current == original }
                        observed = offlineRoute().apply { validate(old) }
                        Playback.enqueueNext(incoming)
                        await { it.playing && it.current == original && it.upcoming == listOf(incoming) }
                    }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    withContext(Dispatchers.Main) { Playback.seek(89_000) }
                    assertEquals("retry ran before queued onLost", 1, withTimeout(6_000) { callsAtLoss.await() })
                    val waiting = await { it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null }
                    assertEquals(first.playbackTurn, waiting.playbackTurn)
                    assertEquals(original, waiting.current)
                    assertEquals(incoming, waiting.pending)
                    assertTrue(waiting.playWhenReady && waiting.sessionActive && !waiting.playing && !waiting.interrupted)
                    assertEquals(listOf(false), connections)
                    withContext(Dispatchers.Main) {
                        val route = checkNotNull(observed)
                        route.available(replacement)
                        route.access(replacement, denied = false)
                        check(!route.allowsPlayback(true))
                    }
                    assertNull("an unvalidated route advanced the handoff", withTimeoutOrNull(400) {
                        Playback.state.first {
                            it.playing || !it.playWhenReady || it.failed != null || it.pending != incoming ||
                                it.current != original || it.playbackTurn != first.playbackTurn ||
                                it.loadStage != PlaybackLoadStage.WAITING_FOR_NETWORK || it.upcoming != listOf(incoming)
                        }
                    })
                    assertEquals(listOf(false), connections)
                    withContext(Dispatchers.Main) {
                        validated = true
                        checkNotNull(observed).capabilities(replacement, online = true, unmetered = true,
                            suspended = false, congested = false)
                    }
                    val result = await { it.playing && it.current == incoming && it.positionMs > 0L || it.failed != null }
                    assertTrue(result.pending == null && result.loadStage == null && !result.interrupted)
                    if (failure == GrantFailure.INTERRUPTED_TWICE) {
                        assertTrue("second reset did not run on the validated route", secondReset.isCompleted)
                        assertEquals(incoming, result.failed)
                        assertEquals(first.current, result.current)
                        assertEquals(first.queue, result.queue)
                        assertEquals(first.playbackTurn, result.playbackTurn)
                        assertEquals(listOf(incoming), result.upcoming)
                        assertFalse(result.playing || result.playWhenReady)
                        assertNull("a second reset must not retry or skip the insert", withTimeoutOrNull(850) {
                            Playback.state.first {
                                it.playing || it.playWhenReady || it.pending != null || it.failed != incoming ||
                                    it.playbackTurn != first.playbackTurn || it.upcoming != first.upcoming
                            }
                        })
                    } else {
                        assertTrue(result.playing && result.playWhenReady && result.localMatch)
                        assertTrue(result.upcoming.isEmpty())
                        assertEquals(TrackChange.AUTO, result.change)
                        assertNotEquals(first.playbackTurn, result.playbackTurn)
                        val history = Playback.events.snapshot().takeLast(2)
                        assertEquals(listOf(PlaybackReason.NETWORK_WAIT, PlaybackReason.RECOVERED), history.map { it.reason })
                        assertTrue(history.all { it.background })
                    }
                    assertEquals(listOf(false, failure != GrantFailure.UNAVAILABLE), connections)
                    assertFalse(PlaybackDisplay.visible.value)
                    assertNull(manager.activeNetwork)
                } finally {
                    try {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        withContext(Dispatchers.Main) {
                            observed?.lost(old)
                            observed?.lost(replacement)
                            Playback.playAt(initial.currentIndex)
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            await { it.current == original && !it.playing && it.pending == null }
                            val index = Playback.state.value.queue.indexOf(incoming)
                            if (index >= 0) Playback.remove(index)
                            Playback.seek(initial.positionMs)
                            await { it.queue == initial.queue && it.positionMs == initial.positionMs && it.upcoming.isEmpty() }
                        }
                    } finally {
                        withContext(Dispatchers.Main) {
                            Playback.exitPlayback()
                            Playback.initialize(app, Catalog::resolve)
                            Catalog.applyPlaybackOptions()
                        }
                    }
                }
            }
        }
    }

    /** The ordinary replay uses no skip cursor. A transient failure can reopen this
     * occurrence once, even with another row waiting in the priority queue.
     */
    @Test fun repeatOneRenewsOnceThenStopsOnPersistentOutage() {
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        assumeTrue("requires an offline silent-pair emulator", manager.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val silent = checkNotNull(initial.queue.single { it != original }.uri)
                val incoming = Track("kg::999999999999:1", "单曲循环验证", audioId = "999999999999", albumId = "1")
                val calls = AtomicInteger()
                try {
                    val first = withContext(Dispatchers.Main) {
                        Playback.initialize(app) { track, _ ->
                            check(track == incoming && manager.activeNetwork == null)
                            when (calls.incrementAndGet()) {
                                1, 3 -> PlaybackSource(silent, localMatch = true)
                                2, 4, 5 -> throw IllegalStateException("模拟取址中断", ApiException.PlaybackUnavailable())
                                else -> error("unexpected extra grant")
                            }
                        }
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                        await { it.playing && it.current == original }
                        offlineRoute().validate(Any())
                        Playback.selectMode(PlayMode.SINGLE)
                        Playback.play(incoming)
                        await { it.playing && it.current == incoming }
                        Playback.enqueueNext(original)
                        await { it.upcoming == listOf(original) }
                    }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    withContext(Dispatchers.Main) { Playback.seek(89_000) }
                    val repeated = await { it.failed != null || it.playing && it.playbackTurn != first.playbackTurn }
                    assertTrue(repeated.playing && repeated.failed == null && repeated.change == TrackChange.AUTO)
                    assertEquals(incoming, repeated.current)
                    assertEquals(first.upcoming, repeated.upcoming)
                    assertTrue(repeated.positionMs < 5_000L)
                    assertEquals(3, calls.get())
                    withContext(Dispatchers.Main) { Playback.seek(89_000) }
                    val stopped = await { it.failed != null || it.playbackTurn != repeated.playbackTurn }
                    assertEquals(incoming, stopped.failed)
                    assertEquals(incoming, stopped.current)
                    assertEquals(first.upcoming, stopped.upcoming)
                    assertFalse(stopped.playing || stopped.playWhenReady || stopped.pending != null)
                    assertEquals(5, calls.get())
                } finally {
                    try {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        withContext(Dispatchers.Main) {
                            Playback.selectMode(initial.mode)
                            Playback.playAll(initial.queue, initial.currentIndex)
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            await { it.current == original && !it.playing && it.pending == null && it.queue == initial.queue }
                            Playback.seek(initial.positionMs)
                            await { it.positionMs == initial.positionMs && it.upcoming.isEmpty() && it.mode == initial.mode }
                        }
                    } finally {
                        withContext(Dispatchers.Main) {
                            Playback.exitPlayback()
                            Playback.initialize(app, Catalog::resolve)
                            Catalog.applyPlaybackOptions()
                        }
                    }
                }
            }
        }
    }

    private fun offlineHandover(pause: Boolean, holdMs: Long = 400, command: HandoffCommand? = null) {
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        assumeTrue("requires an offline silent-pair emulator", manager.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val silent = checkNotNull(initial.queue.single { it != original }.uri)
                val incoming = Track("kg::999999999999:1", "交接测试", audioId = "999999999999", albumId = "1")
                val calls = AtomicInteger()
                val firstRoute = Any()
                val replacement = Any()
                lateinit var route: PreloadRoute<Any>
                try {
                    withContext(Dispatchers.Main) {
                        Playback.initialize(app) { track, _ ->
                            check(track == incoming && manager.activeNetwork == null)
                            when (calls.incrementAndGet()) {
                                1 -> {
                                    route.lost(firstRoute)
                                    throw IllegalStateException("模拟上游暂时不可用", ApiException.PlaybackUnavailable())
                                }
                                2 -> {
                                    check(!pause && route.allowsPlayback(true))
                                    PlaybackSource(silent, localMatch = true)
                                }
                                else -> error("unexpected extra grant")
                            }
                        }
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                        await { it.playing && it.current == original }
                        route = offlineRoute()
                        route.validate(firstRoute)
                        Playback.enqueueNext(incoming)
                    }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    withContext(Dispatchers.Main) { Playback.seek(89_000) }
                    val waiting = await { it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null }
                    assertEquals(1, calls.get())
                    assertEquals(incoming, waiting.pending)
                    assertTrue(waiting.playWhenReady && waiting.sessionActive && !waiting.playing && !waiting.interrupted)
                    interrupt(app) {
                        val held = withTimeout(3_000) { Playback.state.first { it.interrupted || it.failed != null } }
                        assertTrue(held.interrupted && held.playWhenReady && !held.playing)
                        if (command != null) {
                            assertTrue(held.current == original && held.pending == incoming &&
                                held.positionMs >= 89_900L && held.seekRevision == waiting.seekRevision)
                            sendHandoffCommand(app, command)
                        }
                        if (command == HandoffCommand.SEEK_ZERO) {
                            val rewound = withTimeout(3_000) {
                                Playback.state.first { it.seekRevision != held.seekRevision || it.failed != null }
                            }
                            assertEquals(held.seekRevision + 1L, rewound.seekRevision)
                            assertEquals(0L, rewound.positionMs)
                            withContext(Dispatchers.Main) { route.validate(replacement) }
                            assertTrue("Explicit seek did not keep the original paused until GAIN",
                                withTimeoutOrNull(holdMs) {
                                    Playback.state.first {
                                        it.playing || !it.playWhenReady || !it.interrupted || it.failed != null ||
                                            it.pending != null || it.loadStage != null || it.current != original ||
                                            it.playbackTurn != held.playbackTurn || it.seekRevision != rewound.seekRevision ||
                                            it.positionMs != 0L || it.upcoming != listOf(incoming)
                                    }
                                } == null)
                            assertEquals(1, calls.get())
                            return@interrupt
                        }
                        withContext(Dispatchers.Main) { route.validate(replacement) }
                        // Allow the route collector to run. Only a real GAIN may release the grant.
                        val changed = withTimeoutOrNull(holdMs) {
                            Playback.state.first {
                                !it.interrupted || !it.playWhenReady || it.playing || it.failed != null ||
                                    it.pending != incoming || it.current != original || it.playbackTurn != waiting.playbackTurn ||
                                    it.loadStage != PlaybackLoadStage.WAITING_FOR_NETWORK || it.upcoming != listOf(incoming) ||
                                    command == HandoffCommand.PLAY && (it.seekRevision != held.seekRevision ||
                                        it.positionMs < 89_900L)
                            }
                        }
                        assertTrue("Validated handoff changed while focus was away: command=$command " +
                            "position=${changed?.positionMs} seek=${changed?.seekRevision}/${held.seekRevision} " +
                            "pending=${changed?.pending != null} stage=${changed?.loadStage}", changed == null)
                        assertEquals(1, calls.get())
                        if (pause) {
                            withContext(Dispatchers.Main) { Playback.toggle() }
                            val stopped = await { !it.interrupted && !it.playWhenReady }
                            assertTrue(!stopped.playing && stopped.pending == null && stopped.loadStage == null)
                            assertEquals(original, stopped.current)
                        }
                    }
                    if (command == HandoffCommand.SEEK_ZERO) {
                        val resumed = await { it.playing || it.failed != null }
                        assertTrue(resumed.playing && resumed.playWhenReady && !resumed.interrupted &&
                            resumed.current == original && resumed.pending == null && resumed.positionMs < 3_000L)
                        assertEquals(waiting.seekRevision + 1L, resumed.seekRevision)
                        assertEquals(waiting.playbackTurn, resumed.playbackTurn)
                        val advanced = await { it.positionMs > resumed.positionMs || !it.playing }
                        assertTrue(advanced.playing && advanced.current == original && advanced.upcoming == listOf(incoming))
                        assertEquals(1, calls.get())
                    } else if (pause) {
                        assertNull("focus gain overrode pause", withTimeoutOrNull(850) {
                            Playback.state.first {
                                it.playing || it.playWhenReady || it.interrupted || it.pending != null || it.failed != null ||
                                    it.current != original || it.playbackTurn != waiting.playbackTurn || it.upcoming != listOf(incoming)
                            }
                        })
                        assertEquals(1, calls.get())
                    } else {
                        val resumed = await {
                            it.playing && (it.current == incoming || command == HandoffCommand.PLAY) || it.failed != null
                        }
                        assertTrue(resumed.playing && resumed.playWhenReady && resumed.localMatch && !resumed.interrupted)
                        assertEquals(incoming, resumed.current)
                        if (command == HandoffCommand.PLAY) assertEquals(waiting.seekRevision, resumed.seekRevision)
                        assertEquals(TrackChange.AUTO, resumed.change)
                        assertTrue(resumed.upcoming.isEmpty() && resumed.pending == null && resumed.loadStage == null)
                        assertNotEquals(waiting.playbackTurn, resumed.playbackTurn)
                        val advanced = await { it.positionMs > resumed.positionMs || !it.playing }
                        assertTrue(advanced.playing && advanced.current == incoming)
                        assertEquals(resumed.playbackTurn, advanced.playbackTurn)
                        assertEquals(2, calls.get())
                    }
                    assertFalse(PlaybackDisplay.visible.value)
                    assertNull(manager.activeNetwork)
                } finally {
                    try {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        withContext(Dispatchers.Main) {
                            Playback.playAt(initial.currentIndex)
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            await { it.current == original && !it.playing && it.pending == null }
                            val index = Playback.state.value.queue.indexOf(incoming)
                            if (index >= 0) Playback.remove(index)
                            Playback.seek(initial.positionMs)
                            await { it.queue == initial.queue && it.positionMs == initial.positionMs && it.upcoming.isEmpty() }
                        }
                    } finally {
                        withContext(Dispatchers.Main) {
                            Playback.exitPlayback()
                            Playback.initialize(app, Catalog::resolve)
                            Catalog.applyPlaybackOptions()
                        }
                    }
                }
            }
        }
    }

    @Test fun interruptedAutomaticGrantResumesOnceOnNewDefaultNetworkInBackground() {
        SilentPair.requireEmulator()
        assumeTrue(InstrumentationRegistry.getArguments().getString("networkFixture") == "mobile-to-wifi")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val mobile = checkNotNull(manager.getNetworkCapabilities(manager.activeNetwork))
        check(mobile.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        check(mobile.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.WIFI_ON) == 0)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val silent = checkNotNull(initial.queue.single { it != original }.uri)
                val incoming = Track("kg::999999999999:1", "切网测试", audioId = "999999999999", albumId = "1")
                val resolving = CompletableDeferred<Unit>()
                val offline = CompletableDeferred<Unit>()
                var calls = 0
                try {
                    withContext(Dispatchers.Main) {
                        Playback.initialize(app) { track, _ ->
                            check(track == incoming)
                            if (++calls == 1) {
                                resolving.complete(Unit)
                                offline.await()
                                throw IllegalStateException("模拟取址超时", ApiException.Timeout())
                            }
                            check(calls == 2)
                            PlaybackSource(silent, localMatch = true)
                        }
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                        await { it.playing && it.current == original }
                        Playback.enqueueNext(incoming)
                    }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    withContext(Dispatchers.Main) { Playback.seek(89_000) }
                    withTimeout(6_000) { resolving.await() }
                    radio("svc data disable")
                    withTimeout(6_000) { while (manager.activeNetwork != null) delay(50) }
                    // Allow the default-network callback to reach the service looper first.
                    delay(300)
                    offline.complete(Unit)
                    val waiting = await { it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null }
                    assertTrue(waiting.playWhenReady && waiting.sessionActive && waiting.failed == null)
                    assertEquals(original, waiting.current)
                    assertEquals(listOf(incoming), waiting.upcoming)
                    delay(1_000)
                    assertEquals(1, calls)
                    radio("svc wifi enable")
                    val resumed = await { it.playing && it.current == incoming && it.positionMs > 0L || it.failed != null }
                    assertTrue(resumed.playing && resumed.playWhenReady && resumed.localMatch)
                    assertTrue(resumed.upcoming.isEmpty() && resumed.pending == null)
                    assertEquals(TrackChange.AUTO, resumed.change)
                    assertEquals(2, calls)
                    val wifi = checkNotNull(manager.getNetworkCapabilities(manager.activeNetwork))
                    assertTrue(wifi.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                    assertFalse(PlaybackDisplay.visible.value)
                } finally {
                    try {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        withContext(Dispatchers.Main) {
                            Playback.playAt(initial.currentIndex)
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            await { it.current == original && !it.playing && it.pending == null }
                            val index = Playback.state.value.queue.indexOf(incoming)
                            if (index >= 0) Playback.remove(index)
                            Playback.seek(initial.positionMs)
                            await { it.queue == initial.queue && it.positionMs == initial.positionMs }
                        }
                    } finally {
                        withContext(Dispatchers.Main) {
                            Playback.exitPlayback()
                            Playback.initialize(app, Catalog::resolve)
                            Catalog.applyPlaybackOptions()
                        }
                        radio("svc data enable")
                        radio("svc wifi disable")
                    }
                }
            }
        }
    }
}
