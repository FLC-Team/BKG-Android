package cn.flc.bk.player

import android.app.Application
import android.media.session.MediaController
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException

/** The Android decoder drains a real WAV until its loader blocks without EOF or
 * an error. Identity and grants are simulated. The optional mobile-to-wifi
 * fixture uses the emulator's real default-network callbacks.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class StalledHandoverDeviceTest {
    private enum class Outcome {
        REPLACE, PAUSE, ORIGINAL, PAUSE_DURING_GRANT, RETRY_BY_KEY, SAME_ROUTE,
        ORDINARY_ERROR, EDIT_AFTER_TIMEOUT
    }

    @Test fun bufferingStreamMovesToTheNewRouteOnce() = exercise(Outcome.REPLACE)

    @Test fun joinedLocalNextSurvivesOriginalStreamReplacement() = exercise(Outcome.REPLACE, joined = true)

    @Test fun joinedLocalNextSurvivesOriginalStreamRecovery() = exercise(Outcome.ORIGINAL, joined = true)

    @Test fun unchangedValidatedRouteRenewsOnceAfterFifteenSecondsWithoutProgress() =
        exercise(Outcome.SAME_ROUTE)

    @Test fun pauseDuringStallPreventsRenewal() = exercise(Outcome.PAUSE)

    @Test fun originalStreamResumingDuringTheGrantKeepsItsDecoder() = exercise(Outcome.ORIGINAL)

    @Test fun headsetPauseDuringRenewalRejectsLateReplyUntilExplicitResume() =
        exercise(Outcome.PAUSE_DURING_GRANT)

    @Test fun headsetPlayRetriesOnlyTheFailedRecordingAfterStallDeadline() =
        exercise(Outcome.RETRY_BY_KEY)

    @Test fun headsetRetriesOrdinaryStreamErrorOnTheOriginalSession() =
        exercise(Outcome.ORDINARY_ERROR)

    @Test fun headsetRetriesAfterQueueEditsOnTheTimedOutSession() =
        exercise(Outcome.EDIT_AFTER_TIMEOUT)

    /** Dispatch to the original platform session only, never to a global media key target. */
    private fun MediaController.press(code: Int) {
        assertTrue(dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
        dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** The failed grant must leave the original loader a chance to catch up,
     * then stop at its checkpoint rather than consuming the insertion or looping.
     */
    private suspend fun awaitManualRetry(
        since: Long, at: Long, grants: AtomicInteger, sameOccurrence: (PlaybackState) -> Boolean
    ) {
        val stopped = withTimeoutOrNull(18_000) {
            Playback.state.first {
                check(sameOccurrence(it) && !it.playing && it.positionMs in (at - 250L)..(at + 250L))
                check(it.pending == null || it.pending == it.current)
                check(grants.get() == 2)
                it.failed != null
            }
        } ?: run {
            val s = Playback.state.value
            error("No retryable error after ${SystemClock.elapsedRealtime() - since}ms: " +
                "position=${s.positionMs} requested=${s.playWhenReady} stage=${s.loadStage} calls=${grants.get()}")
        }
        val elapsed = SystemClock.elapsedRealtime() - since
        assertTrue("Abandoned the original loader after only ${elapsed}ms", elapsed >= 14_500L)
        fun awaitingKey(s: PlaybackState) = sameOccurrence(s) && s.failed == s.current &&
            !s.error.isNullOrBlank() && !s.playWhenReady && !s.playing && !s.interrupted &&
            s.pending == null && s.loadStage == null && s.positionMs == stopped.positionMs
        assertTrue("Expected an explicit retry on the original row", awaitingKey(stopped))
        assertNull("Retried or advanced without a headset press", withTimeoutOrNull(1_000) {
            Playback.state.first { !awaitingKey(it) }
        })
        assertEquals(2, grants.get())
    }

    private suspend fun await(label: String, condition: (PlaybackState) -> Boolean) =
        withTimeoutOrNull(10_000) { Playback.state.first(condition) } ?: run {
            val s = Playback.state.value
            error("$label position=${s.positionMs} playing=${s.playing} requested=${s.playWhenReady} " +
                "stage=${s.loadStage} pending=${s.pending != null} failed=${s.failed != null}")
        }

    private fun owner(): PlaybackService {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService).also { check(Playback.isCurrent(it)) }
    }

    private fun PlaybackService.deck() = PlaybackService::class.java.getDeclaredField("active")
        .apply { isAccessible = true }.get(this) as ExoPlayer

    @Suppress("UNCHECKED_CAST")
    private fun playbackRoute(): PreloadRoute<Any> {
        val monitor = PlaybackService::class.java.getDeclaredField("monitor")
            .apply { isAccessible = true }.get(owner()) as PreloadMonitor
        return checkNotNull(monitor.playbackRoute) as PreloadRoute<Any>
    }

    private suspend fun wifi(enabled: Boolean) = withContext(Dispatchers.IO) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val command = if (enabled) "svc wifi enable" else "svc wifi disable"
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        Unit
    }

    /** Read six seconds from the selected start in the verified 16 kHz mono PCM fixture. Only the
     * Media3 loader waits. Releasing the player interrupts a blocked read.
     */
    private inner class HeldFile(private val failRead: Boolean = false, private val startMs: Long = 0L) {
        val blocked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        var errorCode: Int? = null
            private set

        fun install(app: Application, service: PlaybackService, file: String): ExoPlayer {
            val player = service.deck()
            val item = checkNotNull(player.currentMediaItem)
            check(player.isPlaying && item.localConfiguration?.uri?.toString() == file)
            val factory = DataSource.Factory {
                val input = ContentDataSource(app)
                object : DataSource by input {
                    private var position = 0L

                    override fun open(dataSpec: DataSpec): Long {
                        check(dataSpec.uri.toString() == file)
                        position = dataSpec.position
                        return input.open(dataSpec)
                    }

                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (length == 0) return 0
                        val left = 44L + (startMs + 6_000L) * 32 - position
                        if (left <= 0 && release.count > 0) {
                            blocked.complete(Unit)
                            try {
                                check(release.await(50, TimeUnit.SECONDS)) { "Fixture gate timed out" }
                            } catch (_: InterruptedException) {
                                // Media3 cancels the loader when the old deck is released.
                                return C.RESULT_END_OF_INPUT
                            }
                        }
                        if (failRead && left <= 0) throw IOException("Synthetic read failure")
                        val size = if (left > 0) minOf(length, left.toInt()) else length
                        return input.read(buffer, offset, size).also { if (it > 0) position += it }
                    }
                }
            }
            player.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) { errorCode = error.errorCode }
            })
            // Keep the service, listener, queue occurrence and media ID. Do not
            // inject a state transition, player error, progress or repair budget.
            PlaybackService::class.java.getDeclaredField("localMatch")
                .apply { isAccessible = true }.setBoolean(service, false)
            val source = ProgressiveMediaSource.Factory(factory)
            // Deliver a real, unclassified loader error without waiting out the
            // extractor's retry backoff. No mocked player or service callback.
            if (failRead) source.setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
            player.setMediaSource(source.createMediaSource(item), startMs)
            player.prepare()
            return player
        }
    }

    /** Observe Media3's real two-item timeline before its first period drains. The
     * public turn and FIFO must still belong to A, including after the repair.
     */
    private suspend fun joinedNext(
        deck: ExoPlayer, next: Track, sameTurn: (PlaybackState) -> Boolean
    ): String {
        val id = withTimeoutOrNull(4_000) {
            while (deck.mediaItemCount != 2) {
                check(deck.isPlaying && sameTurn(Playback.state.value))
                delay(25)
            }
            val state = Playback.state.value
            assertTrue(deck.isPlaying && sameTurn(state) && state.pending == null)
            assertSame(deck, owner().deck())
            assertEquals(0, deck.currentMediaItemIndex)
            val successor = deck.getMediaItemAt(1)
            assertEquals(next.uri, successor.localConfiguration?.uri?.toString())
            assertNotEquals(deck.currentMediaItem?.mediaId, successor.mediaId)
            successor.mediaId
        }
        return checkNotNull(id) { "No gapless successor at ${deck.currentPosition} ms" }
    }

    private fun exercise(outcome: Outcome, joined: Boolean = false) {
        SilentPair.requireEmulator()
        val ordinary = outcome == Outcome.ORDINARY_ERROR
        val queueEdit = outcome == Outcome.EDIT_AFTER_TIMEOUT
        val retryTimeout = outcome == Outcome.RETRY_BY_KEY || queueEdit
        val screenOff = InstrumentationRegistry.getArguments().getString("mediaButtonFixture") == "system-sleep"
        if (screenOff) check(retryTimeout || ordinary || joined)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val radio = InstrumentationRegistry.getArguments().getString("networkFixture") == "mobile-to-wifi"
        fun verified(transport: Int) = checkNotNull(network.activeNetwork).also {
            val caps = checkNotNull(network.getNetworkCapabilities(it))
            check(caps.hasTransport(transport) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }
        fun verifyFixture() {
            if (radio) {
                check(outcome == Outcome.REPLACE && !joined)
                check(Settings.Global.getInt(app.contentResolver, Settings.Global.WIFI_ON) == 0)
                verified(NetworkCapabilities.TRANSPORT_CELLULAR)
                return
            }
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(network.activeNetwork == null)
        }
        verifyFixture()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking(Dispatchers.Main) {
                val initial = await("restore pair") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                val file = checkNotNull(initial.current?.uri)
                val replacement = checkNotNull(initial.queue.single { it.uri != file }.uri)
                val song = Track("kg::999999999996:1", "缓冲接续测试", audioId = "999999999996",
                    albumId = "1", durationMs = 90_000)
                val queue = listOf(song) + initial.queue
                val upcoming = listOf(queue.last())
                val quality = Playback.quality.value
                val startMs = if (joined) 72_000L else 0L
                val held = HeldFile(failRead = ordinary, startMs = startMs)
                val grants = AtomicInteger()
                val renewing = CompletableDeferred<Long>()
                val allowReply = CompletableDeferred<Unit>()
                val replied = CompletableDeferred<Unit>()
                val a = if (radio) verified(NetworkCapabilities.TRANSPORT_CELLULAR) else Any()
                val b = Any()
                var observed: PreloadRoute<Any>? = null
                var explicitRetry = false
                var stalledBuffer: Long? = null
                try {
                    Playback.initialize(app) { target, requested, fresh ->
                        if (!radio) verifyFixture()
                        check(session.isCurrentSession() && target == song && requested == quality && !fresh)
                        when (grants.incrementAndGet()) {
                            1 -> {
                                val route = playbackRoute()
                                observed = route
                                if (radio) withTimeout(5_000) { route.awaitUsable(repairing = true) }
                                else {
                                    check(!route.allowsPlayback(false))
                                    route.available(a)
                                    route.access(a, denied = false)
                                    route.capabilities(a, true, true, false, false)
                                }
                                check(route.validatedRoute == a)
                                PlaybackSource(file, localMatch = true)
                            }
                            2 -> {
                                val expected = when {
                                    radio -> verified(NetworkCapabilities.TRANSPORT_WIFI)
                                    outcome == Outcome.SAME_ROUTE || ordinary -> a
                                    else -> b
                                }
                                check(outcome != Outcome.PAUSE && observed?.validatedRoute == expected)
                                if (ordinary) check(explicitRetry) { "Reopened before headset play" }
                                if (outcome == Outcome.SAME_ROUTE) {
                                    val decoder = owner().deck()
                                    check(decoder.playbackState == Player.STATE_BUFFERING)
                                    check(decoder.bufferedPosition == stalledBuffer)
                                }
                                renewing.complete(SystemClock.elapsedRealtime())
                                if (retryTimeout) {
                                    throw IllegalStateException("模拟网络中断", ApiException.Network())
                                }
                                if (outcome == Outcome.ORIGINAL || outcome == Outcome.PAUSE_DURING_GRANT) {
                                    // A late response can still arrive after cancellation.
                                    withContext(NonCancellable) { withTimeout(10_000) { allowReply.await() } }
                                }
                                replied.complete(Unit)
                                PlaybackSource(replacement, localMatch = true)
                            }
                            3 -> {
                                check(retryTimeout && explicitRetry && observed?.validatedRoute == b)
                                replied.complete(Unit)
                                PlaybackSource(replacement, localMatch = true)
                            }
                            else -> error("Unexpected additional grant")
                        }
                    }
                    Playback.setOptions(preload = joined, smooth = false, gapless = joined,
                        saveBattery = !joined, skipTrailingSilence = false)
                    Playback.playAll(queue)
                    await("first grant") { it.playing && it.localMatch && it.current == song }
                    val service = owner()
                    val route = checkNotNull(observed)
                    val first = held.install(app, service, file)
                    Playback.enqueueNext(upcoming)
                    val baseline = await("original decoder advances") {
                        it.playing && !it.localMatch && it.current == song && it.pending == null &&
                            it.positionMs >= startMs + 350L && it.upcoming == upcoming
                    }
                    val originalSession = if (ordinary || queueEdit)
                        MediaController(app, service.sessions.single().platformToken) else null
                    var revision = baseline.queueRevision
                    fun sameOccurrence(s: PlaybackState) = s.current == song && s.currentIndex == 0 &&
                        s.queue == queue && s.upcoming == upcoming && s.mode == baseline.mode &&
                        s.playbackTurn == baseline.playbackTurn && s.seekRevision == baseline.seekRevision &&
                        s.queueRevision == revision && !s.localOnly
                    fun sameTurn(s: PlaybackState) = sameOccurrence(s) && s.failed == null
                    withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    if (screenOff) SilentPair.setAsleep(app, true)
                    val initialJoin = if (joined) joinedNext(first, upcoming.single(), ::sameTurn) else null
                    withTimeout(5_000) { held.blocked.await() }
                    val stalled = await("real underrun") { !it.playing || it.failed != null }
                    check(sameTurn(stalled) && stalled.playWhenReady && stalled.pending == null)
                    check(service.deck() === first && first.playbackState == Player.STATE_BUFFERING)
                    assertNull(first.playerError)
                    val at = first.currentPosition
                    assertTrue("Expected a drained prefix, position=$at", at - startMs in 4_000L..6_500L)
                    if (joined) {
                        assertEquals(0, first.currentMediaItemIndex)
                        assertTrue("A was already at its boundary", first.duration - at in 11_000L..14_000L)
                    }
                    assertTrue(stalled.positionMs in (at - 250L)..(at + 250L))
                    val since = SystemClock.elapsedRealtime()
                    if (radio) {
                        check(route.validatedRoute == a)
                        wifi(true)
                    } else if (outcome == Outcome.SAME_ROUTE || ordinary) {
                        // Leave every link property untouched. Only a stalled buffer
                        // deadline can authorize a new grant on this same route.
                        check(route.validatedRoute == a)
                        stalledBuffer = first.bufferedPosition
                    } else {
                        route.lost(a)
                        route.available(b)
                        route.access(b, denied = false)
                        check(!route.allowsPlayback(true))
                        delay(350)
                        assertEquals(1, grants.get())
                        route.capabilities(b, true, true, false, false)
                        check(route.validatedRoute == b)
                    }
                    assertNull("A short stall triggered a replacement", withTimeoutOrNull(750) {
                        Playback.state.first { !sameTurn(it) || it.pending != null || it.playing || !it.playWhenReady }
                    })
                    if (outcome != Outcome.RETRY_BY_KEY) {
                        delay((1_100L - (SystemClock.elapsedRealtime() - since)).coerceAtLeast(0))
                        assertTrue("An uninterrupted stall must be visible", Playback.state.value.rebuffering)
                    }
                    assertEquals(1, grants.get())
                    if (outcome == Outcome.PAUSE) {
                        Playback.toggle()
                        val paused = await("pause during stall") { !it.playWhenReady && !it.playing }
                        assertTrue(sameTurn(paused) && paused.pending == null)
                        fun changed(s: PlaybackState) = !sameTurn(s) || s.playing || s.playWhenReady ||
                            s.pending != null || s.positionMs !in (at - 250L)..(at + 250L)
                        assertNull("Watchdog overrode pause", withTimeoutOrNull(4_500) {
                            Playback.state.first(::changed)
                        })
                        held.release.countDown()
                        withTimeout(5_000) {
                            while (first.playbackState != Player.STATE_READY) delay(25)
                        }
                        assertNull("The original loader overrode pause", withTimeoutOrNull(600) {
                            Playback.state.first(::changed)
                        })
                        assertSame(first, service.deck())
                        assertEquals(1, grants.get())
                    } else {
                        val sameRoute = outcome == Outcome.SAME_ROUTE
                        val sent = if (ordinary) {
                            held.release.countDown()
                            val stopped = await("ordinary read failure") { it.failed != null || it.playing }
                            assertTrue(sameOccurrence(stopped) && stopped.failed == song &&
                                !stopped.playWhenReady && !stopped.playing && stopped.pending == null)
                            assertTrue(stopped.positionMs in (at - 250)..(at + 250))
                            since
                        } else {
                            val started = withTimeoutOrNull(if (sameRoute) 19_000L else 9_000L) { renewing.await() }
                                ?: error("No renewal for $outcome: state=${first.playbackState} error=${held.errorCode} " +
                                    "position=${first.currentPosition} calls=${grants.get()} stage=${Playback.state.value.loadStage}")
                            val minimum = if (sameRoute) 14_500L else 3_500L
                            assertTrue("Renewed too early after ${started - since}ms", started - since >= minimum)
                            started
                        }
                        if (sameRoute) assertEquals(a, route.validatedRoute)
                        val headset = if (outcome == Outcome.PAUSE_DURING_GRANT)
                            MediaController(app, service.sessions.single().platformToken) else null
                        val originalWins = outcome == Outcome.ORIGINAL || headset != null
                        if (originalWins) {
                            assertSame(first, service.deck())
                            assertEquals(Player.STATE_BUFFERING, first.playbackState)
                            if (headset != null) {
                                val resolving = Playback.state.value
                                assertTrue(sameTurn(resolving) && resolving.pending == song &&
                                    resolving.playWhenReady && !resolving.playing && !replied.isCompleted)
                                headset.press(KeyEvent.KEYCODE_HEADSETHOOK)
                                val paused = await("headset cancels pending grant") {
                                    !it.playWhenReady || it.playing || it.failed != null
                                }
                                assertTrue(sameTurn(paused) && !paused.playWhenReady && !paused.playing &&
                                    paused.pending == null && paused.loadStage == null && !replied.isCompleted)
                            }
                            held.release.countDown()
                        }
                        if (headset != null) {
                            // Both sources become usable while the listener still wants silence.
                            fun changed(s: PlaybackState) = !sameTurn(s) || s.playing || s.playWhenReady ||
                                s.pending != null || s.loadStage != null || service.deck() !== first ||
                                s.positionMs !in (at - 250L)..(at + 250L)
                            withTimeout(5_000) {
                                while (first.playbackState != Player.STATE_READY) {
                                    assertFalse(changed(Playback.state.value))
                                    delay(25)
                                }
                            }
                            assertFalse(first.playWhenReady || first.isPlaying || changed(Playback.state.value))
                            allowReply.complete(Unit)
                            withTimeout(3_000) { replied.await() }
                            assertNull("Renewal overrode headset pause", withTimeoutOrNull(1_200) {
                                Playback.state.first(::changed)
                            })
                            assertSame(first, service.deck())
                            assertEquals(2, grants.get())
                        }
                        val retry = originalSession ?: if (outcome == Outcome.RETRY_BY_KEY)
                            MediaController(app, service.sessions.single().platformToken) else null
                        if (retry != null) {
                            if (retryTimeout) {
                                awaitManualRetry(since, at, grants, ::sameOccurrence)
                                assertNull(held.errorCode)
                            }
                            if (originalSession != null) {
                                val checkpoint = Playback.state.value.positionMs
                                if (queueEdit) {
                                    Playback.cancelNext(upcoming.single())
                                    val cancelled = Playback.state.value
                                    assertTrue(cancelled.upcoming.isEmpty() && cancelled.queue == queue &&
                                        cancelled.current == song && cancelled.failed == song &&
                                        cancelled.playbackTurn == baseline.playbackTurn &&
                                        cancelled.positionMs == checkpoint && !cancelled.playWhenReady)
                                    assertEquals(revision + 1, cancelled.queueRevision)
                                    Playback.enqueueNext(upcoming)
                                    revision += 2
                                }
                                // Idle release runs after 750 ms. The original token
                                // must outlive both the error and a queue-only edit.
                                assertNull("Lost the failed row or retried before headset play: $outcome",
                                    withTimeoutOrNull(1_250) {
                                        Playback.state.first {
                                            !sameOccurrence(it) || it.failed != song || it.error.isNullOrBlank() ||
                                                it.playing || it.playWhenReady || it.interrupted || it.pending != null ||
                                                it.loadStage != null || it.positionMs != checkpoint
                                        }
                                    })
                                assertTrue("Released the original session: $outcome", Playback.isCurrent(service))
                                assertTrue(Playback.state.value.let { it.sessionActive && it.waitingForStreamRetry && !it.selectionFailed })
                                assertEquals(if (ordinary) 1 else 2, grants.get())
                                if (ordinary) assertEquals(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, held.errorCode)
                            }
                            assertEquals(retry.sessionToken, service.sessions.single().platformToken)
                            explicitRetry = true
                        }
                        val start = if (originalWins || retry != null) SystemClock.elapsedRealtime() else sent
                        headset?.press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                        if (screenOff && !joined) SilentPair.systemHeadset(app) else retry?.press(KeyEvent.KEYCODE_HEADSETHOOK)
                        val resumed = await("resume original recording") {
                            it.playing && it.pending == null || it.failed != null &&
                                (retry == null || grants.get() >= (if (ordinary) 2 else 3))
                        }
                        val elapsed = SystemClock.elapsedRealtime() - start
                        assertTrue(sameTurn(resumed) && resumed.playing && resumed.playWhenReady)
                        if (retry != null) assertNull(resumed.error)
                        else assertFalse("Still reporting a stall after playback resumed", resumed.rebuffering)
                        assertTrue(resumed.positionMs in (at - 250)..(at + elapsed + 500))
                        val winner = service.deck()
                        if (originalWins) assertSame(first, winner) else assertNotSame(first, winner)
                        assertEquals(if (originalWins) file else replacement,
                            winner.currentMediaItem?.localConfiguration?.uri?.toString())
                        val advanced = await("resumed clock") { it.positionMs >= resumed.positionMs + 350 || !it.playing }
                        assertTrue(sameTurn(advanced) && advanced.playing && advanced.pending == null)
                        if (headset == null) {
                            allowReply.complete(Unit)
                            withTimeout(3_000) { replied.await() }
                        }
                        assertNull("A late grant replaced or rewound the winner", withTimeoutOrNull(1_200) {
                            Playback.state.first {
                                !sameTurn(it) || !it.playing || !it.playWhenReady || it.pending != null ||
                                    it.positionMs < advanced.positionMs || service.deck() !== winner
                            }
                        })
                        assertSame(winner, service.deck())
                        assertEquals(if (retryTimeout) 3 else 2, grants.get())
                        if (joined) {
                            val next = upcoming.single()
                            val rebuilt = joinedNext(winner, next, ::sameTurn)
                            assertNotEquals("Reused the discarded preview", initialJoin, rebuilt)
                            val continued = withTimeout(16_000) {
                                Playback.state.first { state ->
                                    assertNull(state.failed)
                                    assertTrue(state.playWhenReady && !PlaybackDisplay.visible.value)
                                    if (state.current == song) {
                                        assertTrue(sameTurn(state))
                                        false
                                    } else {
                                        assertEquals(next, state.current)
                                        assertEquals(queue, state.queue)
                                        assertEquals(baseline.playbackTurn + 1, state.playbackTurn)
                                        assertTrue(state.upcoming.isEmpty())
                                        state.playing && state.pending == null && state.positionMs >= 500L
                                    }
                                }
                            }
                            if (screenOff) assertFalse(app.getSystemService(PowerManager::class.java)!!.isInteractive)
                            assertEquals(TrackChange.AUTO, continued.change)
                            assertSame(winner, service.deck())
                            assertEquals(1, winner.mediaItemCount)
                            assertEquals(rebuilt, winner.currentMediaItem?.mediaId)
                            assertEquals(2, grants.get())
                        }
                        if (originalSession != null) {
                            assertEquals(originalSession.sessionToken, service.sessions.single().platformToken)
                            Playback.exitPlayback()
                            assertFalse(Playback.isCurrent(service))
                            assertFalse(Playback.hasResumeTarget())
                            val exited = Playback.state.value
                            assertFalse(exited.sessionActive || exited.playing || exited.playWhenReady)
                        }
                        if (screenOff) assertFalse(app.getSystemService(PowerManager::class.java)!!.isInteractive)
                    }
                    if (!ordinary) assertNull("No decoder error should drive the handover", held.errorCode)
                    assertFalse(PlaybackDisplay.visible.value)
                    if (radio) assertEquals(verified(NetworkCapabilities.TRANSPORT_WIFI), route.validatedRoute)
                    else verifyFixture()
                } finally {
                    held.release.countDown()
                    allowReply.complete(Unit)
                    withContext(NonCancellable) {
                        try {
                            if (radio) wifi(false) else {
                                observed?.lost(a)
                                observed?.lost(b)
                            }
                            withContext(Dispatchers.IO) {
                                if (screenOff) SilentPair.setAsleep(app, false)
                                scenario.moveToState(Lifecycle.State.RESUMED)
                            }
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore files") {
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
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertEquals(initial.upcoming, restored.upcoming)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
                if (radio) withTimeout(10_000) {
                    while (network.activeNetwork != a ||
                        Settings.Global.getInt(app.contentResolver, Settings.Global.WIFI_ON) != 0) delay(100)
                }
                verifyFixture()
            }
        }
    }
}
