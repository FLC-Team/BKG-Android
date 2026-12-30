package cn.flc.bk.player

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.media.session.MediaController
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException

/** The process survives, but the paused playback session has been released. Deliver the
 * task-removal and media-button callbacks directly, without changing Android's task stack
 * or sending a key to another app. No radio changes. Route events, grants and source
 * timeouts are synthetic. Every decoder plays a verified silent WAV.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class ResumeRouteDeviceTest {
    private suspend fun await(label: String, predicate: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(8_000) { Playback.state.first(predicate) } ?: run {
            val s = Playback.state.value
            error("$label index=${s.currentIndex} position=${s.positionMs} stage=${s.loadStage} " +
                "playing=${s.playing} requested=${s.playWhenReady} session=${s.sessionActive} failed=${s.failed != null}")
        }

    private fun attachment() = Playback::class.java.getDeclaredField("ownerRef")
        .apply { isAccessible = true }.get(Playback) as WeakReference<*>

    private fun attachedService() = attachment().get() as PlaybackService?

    private fun owner() = attachedService()?.also { check(Playback.isCurrent(it)) }

    /** Observe the new service's actual offline route before injecting a replacement. */
    @Suppress("UNCHECKED_CAST")
    private fun offlineRoute(): PreloadRoute<Any> {
        val monitor = PlaybackService::class.java.getDeclaredField("monitor")
            .apply { isAccessible = true }.get(checkNotNull(owner())) as PreloadMonitor
        return (checkNotNull(monitor.playbackRoute) as PreloadRoute<Any>).also {
            check(!it.allowsPlayback(false))
        }
    }

    private enum class Outcome { FIRST_GRANT, RETRY, STREAM_AFTER_RETRY, PAUSE, RESET_TWICE, HTTP_FAILURE }
    private enum class Command { RECEIVER, SYSTEM_PLAY, SYSTEM_PREPARE }

    @Test fun receiverPlayWaitsForVerifiedRouteBeforeFirstResumeGrant() = resume(Outcome.FIRST_GRANT)

    @Test fun receiverRetriesResetGrantOnceAfterReplacementIsValidated() = resume(Outcome.RETRY)

    @Test fun receiverRetryStillAllowsOneStreamRepairAfterPlaybackAdvances() =
        resume(Outcome.STREAM_AFTER_RETRY)

    @Test fun pauseWhileReceiverWaitsForReplacementCancelsRetry() = resume(Outcome.PAUSE)

    @Test fun aSecondResetStopsAtTheOriginalCheckpoint() = resume(Outcome.RESET_TWICE)

    @Test fun aGatewayResponseCannotTriggerAFreshResumeConnection() = resume(Outcome.HTTP_FAILURE)

    @Test fun systemPlayAfterPauseWaitsForValidation() = resume(Outcome.FIRST_GRANT, Command.SYSTEM_PLAY)

    @Test fun systemPlayAfterPauseRetriesOneReset() = resume(Outcome.RETRY, Command.SYSTEM_PLAY)

    @Test fun standaloneSystemPrepareDoesNotResolvePausedSong() = resume(Outcome.FIRST_GRANT, Command.SYSTEM_PREPARE)

    @Test fun receiverHeadsetHookCancelsOfflineResumeAfterRepeatedPlay() =
        resume(Outcome.FIRST_GRANT, cancelWith = KeyEvent.KEYCODE_HEADSETHOOK)

    @Test fun receiverPlayPauseCancelsOfflineResumeAfterRepeatedPlay() =
        resume(Outcome.FIRST_GRANT, cancelWith = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)

    @Test fun receiverHeadsetHookCancelsResolvingResumeAfterRepeatedPlay() =
        resume(Outcome.FIRST_GRANT, cancelDuringGrant = KeyEvent.KEYCODE_HEADSETHOOK)

    @Test fun receiverPlayPauseCancelsResolvingResumeAfterRepeatedPlay() =
        resume(Outcome.FIRST_GRANT, cancelDuringGrant = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)

    @Test fun receiverHeadsetHookCancelsBeforeQueueRestoreAfterRepeatedPlay() =
        resume(Outcome.FIRST_GRANT, cancelDuringRestore = KeyEvent.KEYCODE_HEADSETHOOK)

    @Test fun receiverPlayPauseCancelsBeforeQueueRestoreAfterRepeatedPlay() =
        resume(Outcome.FIRST_GRANT, cancelDuringRestore = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)

    @Test fun liveHeadsetHookCancelsBeforeQueueRestoreAfterRepeatedPlay() =
        resume(Outcome.FIRST_GRANT, cancelDuringRestore = KeyEvent.KEYCODE_HEADSETHOOK, liveRestore = true)

    @Test fun livePlayPauseCancelsBeforeQueueRestoreAfterRepeatedPlay() =
        resume(Outcome.FIRST_GRANT, cancelDuringRestore = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, liveRestore = true)

    @Test fun twoPlayKeysBeforeServiceAttachmentKeepColdRestore() =
        resume(Outcome.FIRST_GRANT, beforeAttach = KeyEvent.KEYCODE_MEDIA_PLAY)

    @Test fun headsetHookBeforeServiceAttachmentCancelsColdRestore() =
        resume(Outcome.FIRST_GRANT, beforeAttach = KeyEvent.KEYCODE_HEADSETHOOK)

    @Test fun playPauseBeforeServiceAttachmentCancelsColdRestore() =
        resume(Outcome.FIRST_GRANT, beforeAttach = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)

    /** Forward both start requests to Android synchronously from the same main
     * callback. No receiver, intent transformation or service lifecycle is mocked.
     */
    private suspend fun dispatchBeforeAttachment(app: Application, second: Int) {
        val old = attachment()
        check(old.get() == null && !Playback.waitingForService())
        var starts = 0
        val receiverContext = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent): ComponentName? {
                check(service.action == RESUME_BUTTON && service.component?.className == PlaybackService::class.java.name)
                check(attachment() === old && old.get() == null)
                val component = super.startForegroundService(service)
                check(component?.className == PlaybackService::class.java.name)
                starts++
                return component
            }
        }
        val receiver = ResumeButtonReceiver()
        for (code in intArrayOf(KeyEvent.KEYCODE_MEDIA_PLAY, second)) {
            val now = SystemClock.uptimeMillis()
            val event = Intent(app, ResumeButtonReceiver::class.java)
                .setAction(Intent.ACTION_MEDIA_BUTTON)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
            receiver.onReceive(receiverContext, event)
        }
        assertEquals("Both keys must reach Android before attachment", 2, starts)
        assertSame(old, attachment())
        // Even a same-loop attach followed by detach replaces the weak reference.
        // Wait for that handshake before unblocking the real queue read.
        withTimeout(4_000) { while (attachment() === old) delay(15) }
        if (second == KeyEvent.KEYCODE_MEDIA_PLAY) {
            val service = checkNotNull(attachedService())
            val token = service.sessions.single().platformToken
            delay(350)
            assertSame("Repeated PLAY retired the first restore", service, attachedService())
            assertEquals(token, service.sessions.single().platformToken)
        } else {
            assertTrue("Second key $second was lost between foreground starts", withTimeoutOrNull(2_000) {
                while (attachedService() != null) delay(15)
                true
            } == true)
        }
        assertNull(Playback.restoredScope.value)
        assertTrue(Playback.hasResumeTarget())
    }

    /** Queue an actual storage reload behind the last pause write. Only the disk
     * worker blocks. The process and guest login survive, but the receiver has
     * no restored queue or decoder until the second physical press is delivered.
     */
    private suspend fun coldRestore(
        before: PlaybackState, keyCode: Int, grants: AtomicInteger, liveContext: Application?,
        beforeAttachContext: Application?, deliver: suspend (Int) -> Unit
    ): PlaybackState = coroutineScope {
        val disk = Playback::class.java.getDeclaredField("disk")
            .apply { isAccessible = true }.get(Playback) as CoroutineDispatcher
        val load = Playback::class.java.getDeclaredMethod("load").apply { isAccessible = true }
        val restoring = PlaybackService::class.java.getDeclaredField("restoringButton")
            .apply { isAccessible = true }
        val reading = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val gate = launch(disk) {
            reading.complete(Unit)
            check(release.await(12, TimeUnit.SECONDS)) { "Queue restore fixture timed out" }
        }
        try {
            withTimeout(5_000) { reading.await() }
            withContext(Dispatchers.Main) {
                check(attachedService() == null && Playback.hasResumeTarget())
                load.invoke(Playback)
                check(Playback.restoredScope.value == null && Playback.state.value.queue.isEmpty())
                if (beforeAttachContext != null) {
                    dispatchBeforeAttachment(beforeAttachContext, keyCode)
                    assertEquals(1, grants.get())
                    return@withContext
                }
                deliver(KeyEvent.KEYCODE_MEDIA_PLAY)
                withTimeout(4_000) {
                    while (attachedService() == null) delay(15)
                }
                val service = checkNotNull(attachedService())
                val token = service.sessions.single().platformToken
                check(restoring.getBoolean(service) && !Playback.isCurrent(service))
                // Android may now route keys to the new platform session even
                // while its queue is empty. Never send a key to any other app.
                val controller = liveContext?.let { MediaController(it, token) }
                suspend fun send(code: Int) {
                    if (controller == null) return deliver(code)
                    val now = SystemClock.uptimeMillis()
                    assertTrue(controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0)))
                    controller.dispatchMediaButtonEvent(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0))
                }
                send(KeyEvent.KEYCODE_MEDIA_PLAY)
                if (controller != null) delay(350) // Allow the platform PLAY callback to reach the session.
                assertSame("Repeated PLAY replaced the cold session", service, attachedService())
                assertEquals(token, service.sessions.single().platformToken)
                assertTrue("Repeated PLAY cancelled the cold request", restoring.getBoolean(service))
                assertNull(Playback.restoredScope.value)
                send(keyCode)
                if (controller != null) {
                    assertTrue("Platform key $keyCode did not cancel the cold request", withTimeoutOrNull(2_000) {
                        while (attachedService() === service && restoring.getBoolean(service)) delay(15)
                        true
                    } == true)
                    assertNull(Playback.restoredScope.value)
                }
                assertTrue("Cancelling must retain the last played proof", Playback.hasResumeTarget())
                assertEquals(1, grants.get())
            }
        } finally {
            release.countDown()
            withContext(NonCancellable) {
                gate.join()
                withTimeout(8_000) { Playback.restoredScope.first { it != null } }
            }
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) {
            val restored = Playback.state.value
            assertTrue(restored.queue == before.queue && restored.currentIndex == before.currentIndex &&
                restored.mode == before.mode && restored.upcoming == before.upcoming &&
                restored.positionMs == before.positionMs && restored.playbackTurn != 0L)
            return@coroutineScope restored
        }
        fun quiet(s: PlaybackState) = s.queue == before.queue && s.currentIndex == before.currentIndex &&
            s.mode == before.mode && s.upcoming == before.upcoming && s.positionMs == before.positionMs &&
            !s.playWhenReady && !s.playing && !s.interrupted && !s.sessionActive &&
            s.pending == null && s.failed == null && s.loadStage == null
        assertNull("Late queue restore overrode key $keyCode", withTimeoutOrNull(1_200) {
            Playback.state.first { !quiet(it) }
        })
        withContext(Dispatchers.Main) {
            assertTrue(Playback.hasResumeTarget())
            assertNull("Cancelled cold service stayed attached", attachedService())
            assertEquals("Cancelled restore requested a grant", 1, grants.get())
            Playback.state.value.also { assertTrue(quiet(it) && it.playbackTurn != 0L) }
        }
    }

    /** Simulate a resolver that has already sent its request and delivers the result
     * even when the player has cancelled the job. Never block the service looper.
     */
    private class HeldGrant {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()

        suspend fun delayed(source: PlaybackSource) = withContext(NonCancellable) {
            started.complete(Unit)
            withTimeout(8_000) { release.await() }
            returned.complete(Unit)
            source
        }
    }

    /** Use the platform token of the just-created session, not a stale notification.
     * Resume from the pause acknowledgement on Main, before the empty session retires.
     * In the PLAY cases Media3 alone chooses whether to issue an implicit prepare.
     */
    private suspend fun sendSystemCommand(
        app: Application, command: Command, checkpoint: Long, sameRow: (PlaybackState) -> Boolean
    ) {
        withContext(Dispatchers.Main) {
            val service = checkNotNull(owner())
            val token = service.sessions.single().platformToken
            val controls = MediaController(app, token).transportControls
            controls.pause()
            val paused = await("system pause while waiting") {
                !it.playWhenReady && !it.playing && it.pending == null
            }
            assertTrue(sameRow(paused) && paused.failed == null && paused.loadStage == null &&
                paused.positionMs == checkpoint && !paused.sessionActive)
            check(owner() === service && service.sessions.single().platformToken == token)
            when (command) {
                Command.SYSTEM_PLAY -> controls.play()
                Command.SYSTEM_PREPARE -> controls.prepare()
                Command.RECEIVER -> error("No platform command requested")
            }
        }
    }

    private suspend fun verifyAdvance(
        start: Long, position: Long, sameRow: (PlaybackState) -> Boolean
    ) {
        val resumed = await("resume grant") { it.playing || it.failed != null }
        assertTrue(sameRow(resumed) && resumed.playing && resumed.playWhenReady && resumed.localMatch &&
            resumed.pending == null && resumed.failed == null && resumed.loadStage == null)
        val elapsed = SystemClock.elapsedRealtime() - start
        assertTrue(resumed.positionMs in (position - 200)..(position + elapsed + 500))
        val advanced = await("advancing in background") { it.positionMs >= resumed.positionMs + 350 }
        assertTrue(sameRow(advanced) && advanced.playing && advanced.pending == null)
    }

    /** The WAV only stands in for the media bytes. Inject a stream timeout on the
     * real decoder thread without touching the grant or recovery counters.
     */
    private fun interruptStream(service: PlaybackService): ExoPlayer {
        check(Playback.isCurrent(service))
        val player = PlaybackService::class.java.getDeclaredField("active")
            .apply { isAccessible = true }.get(service) as ExoPlayer
        check(player.isPlaying && Playback.state.value.localMatch)
        PlaybackService::class.java.getDeclaredField("localMatch")
            .apply { isAccessible = true }.setBoolean(service, false)
        player.createMessage { _, _ ->
            throw ExoPlaybackException.createForSource(
                IOException("synthetic stream timeout"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            )
        }.send()
        return player
    }

    /** The fresh pre-response grant already succeeded. A later media timeout must
     * wait for a new verified link and restore the audible clock once, never loop.
     */
    private suspend fun verifyStreamRepair(
        route: PreloadRoute<Any>, previous: Any, grants: AtomicInteger, sameRow: (PlaybackState) -> Boolean
    ) = withContext(Dispatchers.Main) {
        val service = checkNotNull(owner())
        val before = Playback.state.value
        val song = checkNotNull(before.current)
        val next = Any()
        route.lost(previous)
        try {
            val original = interruptStream(service)
            val waiting = await("stream interrupted after successful receiver retry") {
                it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null
            }
            assertEquals(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, original.playerError?.errorCode)
            assertTrue("The cold grant retry consumed the stream repair, stage=${waiting.loadStage}",
                sameRow(waiting) && waiting.pending == song && waiting.failed == null && waiting.playWhenReady &&
                    !waiting.playing && waiting.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK)
            assertTrue(waiting.positionMs >= before.positionMs - 200L)
            route.available(next)
            route.access(next, denied = false)
            check(!route.allowsPlayback(true))
            assertNull("Unvalidated link resumed the failed stream", withTimeoutOrNull(450) {
                Playback.state.first {
                    !sameRow(it) || it.pending != song || it.playing || !it.playWhenReady || it.failed != null ||
                        it.positionMs != waiting.positionMs || it.loadStage != PlaybackLoadStage.WAITING_FOR_NETWORK
                }
            })
            assertEquals(3, grants.get())

            val start = SystemClock.elapsedRealtime()
            route.capabilities(next, online = true, unmetered = true, suspended = false, congested = false)
            val resumed = await("stream repair on the third link") { it.playing || it.failed != null }
            assertTrue(sameRow(resumed) && resumed.playing && resumed.playWhenReady &&
                resumed.pending == null && resumed.failed == null && resumed.loadStage == null)
            val elapsed = SystemClock.elapsedRealtime() - start
            assertTrue(resumed.positionMs in (waiting.positionMs - 200)..(waiting.positionMs + elapsed + 500))
            assertEquals(4, grants.get())

            // Keep this link fully usable so an accidental second repair cannot hide offline.
            assertTrue(route.allowsPlayback(true))
            val repaired = interruptStream(service)
            assertNotSame(original, repaired)
            val stopped = await("second stream error must require manual retry") {
                it.pending != null || it.failed != null
            }
            assertTrue(sameRow(stopped) && stopped.failed == song && stopped.pending == null &&
                !stopped.playWhenReady && !stopped.playing)
            assertNull("Automatic replay after a second stream error", withTimeoutOrNull(1_050) {
                Playback.state.first { it.playing || it.playWhenReady || it.pending != null }
            })
            assertEquals("Unexpected extra grant after the stream retry", 4, grants.get())
        } finally {
            route.lost(next)
        }
    }

    private fun resume(
        outcome: Outcome, command: Command = Command.RECEIVER,
        cancelWith: Int? = null, cancelDuringGrant: Int? = null, cancelDuringRestore: Int? = null,
        liveRestore: Boolean = false, beforeAttach: Int? = null
    ) {
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun requireOffline() {
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(manager.activeNetwork == null)
        }
        requireOffline()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await("restore pair") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                check(Catalog.prefs.queueRestore() == QueueRestore.FULL)
                val silent = checkNotNull(initial.current?.uri)
                val song = Track("kg::999999999999:1", "后台恢复测试", audioId = "999999999999",
                    albumId = "1", durationMs = 90_000)
                val queue = listOf(song) + initial.queue
                val quality = Playback.quality.value
                val grants = AtomicInteger()
                val token = Any()
                val replacement = Any()
                val main = Handler(Looper.getMainLooper())
                val grantsAtLoss = CompletableDeferred<Int>()
                val held = cancelDuringGrant?.let { HeldGrant() }
                var route: PreloadRoute<Any>? = null
                var validated = false
                var replacementValidated = false
                withContext(Dispatchers.Main) { check(owner() == null) }
                try {
                    val paused = withContext(Dispatchers.Main) {
                        Playback.initialize(app) { target, requested, freshConnection ->
                            val call = grants.incrementAndGet()
                            requireOffline()
                            assertEquals("Fresh connection is only for retry", call == 3 && held == null, freshConnection)
                            check(target == song && requested == quality && session.isCurrentSession())
                            when (call) {
                                1 -> Unit // Initial foreground playback establishes the real resume target.
                                2 -> {
                                    val first = checkNotNull(route)
                                    check(validated && first.allowsPlayback(false))
                                    if (outcome == Outcome.HTTP_FAILURE) {
                                        throw IllegalStateException("模拟网关已响应", ApiException.PlaybackUnavailable())
                                    }
                                    if (outcome != Outcome.FIRST_GRANT) {
                                        // The socket fails just before Android reports the route loss.
                                        // Capture any premature retry before delivering onLost.
                                        check(Looper.myLooper() == main.looper && first.allowsPlayback(true))
                                        check(main.post {
                                            val count = grants.get()
                                            first.lost(token)
                                            grantsAtLoss.complete(count)
                                        })
                                        throw IllegalStateException("模拟响应前连接重置",
                                            ApiException.PlaybackConnectionInterrupted())
                                    }
                                }
                                3 -> if (held != null) {
                                    check(held.returned.isCompleted && replacementValidated &&
                                        route?.allowsPlayback(false) == true)
                                } else {
                                    check(replacementValidated && route?.allowsPlayback(true) == true)
                                    if (outcome == Outcome.RESET_TWICE) {
                                        throw IllegalStateException("第二次连接重置",
                                            ApiException.PlaybackConnectionInterrupted())
                                    }
                                    check(outcome == Outcome.RETRY || outcome == Outcome.STREAM_AFTER_RETRY)
                                }
                                4 -> check(outcome == Outcome.STREAM_AFTER_RETRY && route?.allowsPlayback(true) == true)
                                else -> error("Unexpected additional grant")
                            }
                            val source = PlaybackSource(silent, localMatch = true)
                            if (call == 2 && held != null) held.delayed(source) else source
                        }
                        Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                        Playback.playAll(queue)
                        await("play confirmed catalogue row") { it.current == song && it.playing }
                        Playback.enqueueNext(queue.last())
                        await("heard before pause") {
                            it.current == song && it.playing && it.positionMs >= 350 &&
                                it.upcoming == listOf(queue.last())
                        }
                        Playback.toggle()
                        await("pause") { it.current == song && !it.playWhenReady && !it.playing && it.pending == null }
                        // A fixed paused seek avoids testing the timing of the last render callback.
                        Playback.seek(8_000)
                        await("paused checkpoint") { !it.playing && !it.playWhenReady && it.positionMs == 8_000L }
                    }
                    assertEquals(1, grants.get())
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    val retired = withContext(Dispatchers.Main) {
                        // An explicit exit would erase the last-played proof. A paused task
                        // removal retires the decoder and leaves the proof for the receiver.
                        checkNotNull(owner()).onTaskRemoved(Intent(app, MainActivity::class.java))
                        check(owner() == null && Playback.hasResumeTarget() && !Playback.waitingForService())
                        Playback.state.value
                    }
                    assertFalse(retired.sessionActive || retired.playing || retired.playWhenReady)
                    assertTrue(retired.current == song && retired.queue == queue && retired.upcoming == paused.upcoming)
                    assertEquals(paused.positionMs, retired.positionMs)

                    // Each fallback is a new physical press, not a replay of the wake-up broadcast.
                    suspend fun deliver(code: Int) = withContext(Dispatchers.Main) {
                        requireOffline()
                        val now = SystemClock.uptimeMillis()
                        val event = Intent(app, ResumeButtonReceiver::class.java)
                            .setAction(Intent.ACTION_MEDIA_BUTTON)
                            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
                        ResumeButtonReceiver().onReceive(app, event)
                    }
                    // Reload creates a fresh turn. Use it for all the usual
                    // network, position and queue assertions.
                    val secondKey = beforeAttach ?: cancelDuringRestore
                    val detached = if (secondKey == null) retired
                        else coldRestore(retired, secondKey, grants, app.takeIf { liveRestore },
                            app.takeIf { beforeAttach != null }, ::deliver)
                    fun sameQueue(s: PlaybackState) = s.current == song && s.currentIndex == detached.currentIndex &&
                        s.queue == detached.queue && s.upcoming == detached.upcoming && s.mode == detached.mode &&
                        s.queueRevision == detached.queueRevision && s.seekRevision == detached.seekRevision
                    fun sameRow(s: PlaybackState) = sameQueue(s) && s.playbackTurn == detached.playbackTurn
                    fun waiting(s: PlaybackState) = sameRow(s) && s.pending == song && s.playWhenReady &&
                        !s.playing && s.failed == null && s.positionMs == detached.positionMs &&
                        s.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK

                    // A third press would hide an accidentally cancelled PLAY/PLAY pair.
                    if (beforeAttach != KeyEvent.KEYCODE_MEDIA_PLAY) deliver(KeyEvent.KEYCODE_MEDIA_PLAY)
                    val pending = await("receiver waiting for network") {
                        it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || grants.get() > 1 || it.failed != null
                    }
                    assertEquals("Receiver requested a grant while offline", 1, grants.get())
                    assertTrue(waiting(pending))
                    withContext(Dispatchers.Main) {
                        val first = offlineRoute()
                        route = first
                        first.available(token)
                        first.access(token, denied = false)
                        first.capabilities(token, online = false, unmetered = true,
                            suspended = false, congested = false)
                        check(!first.allowsPlayback(false))
                    }
                    assertTrue("Unverified network woke playback", withTimeoutOrNull(450) {
                        Playback.state.first { !waiting(it) }
                    } == null)
                    assertEquals(1, grants.get())
                    fun remainsPaused(s: PlaybackState) = sameQueue(s) && s.positionMs == detached.positionMs &&
                        !s.playWhenReady && !s.playing && s.pending == null && s.loadStage == null && s.failed == null
                    if (cancelWith != null) {
                        val staged = PlaybackService::class.java.getDeclaredField("staged").apply { isAccessible = true }
                        val (service, candidate) = withContext(Dispatchers.Main) {
                            val live = checkNotNull(owner())
                            val decoder = PlaybackService::class.java.getDeclaredField("active")
                                .apply { isAccessible = true }.get(live) as Player
                            check(decoder.mediaItemCount == 0 && decoder.playbackState == Player.STATE_IDLE)
                            check(waiting(Playback.state.value) && Playback.hasResumeTarget())
                            live to checkNotNull(staged.get(live))
                        }
                        deliver(KeyEvent.KEYCODE_MEDIA_PLAY)
                        assertNull("Repeated PLAY changed the pending resume", withTimeoutOrNull(450) {
                            Playback.state.first { !waiting(it) }
                        })
                        assertEquals("Repeated PLAY requested a second grant", 1, grants.get())
                        withContext(Dispatchers.Main) {
                            check(owner() === service && waiting(Playback.state.value))
                            assertSame("Repeated PLAY restarted the network wait", candidate, staged.get(service))
                            deliver(cancelWith)
                            val pausedByKey = await("fallback key $cancelWith cancels pending resume") {
                                !it.playWhenReady || it.failed != null || it.playing
                            }
                            assertTrue("Fallback must preserve the paused checkpoint",
                                sameRow(pausedByKey) && remainsPaused(pausedByKey) && !pausedByKey.sessionActive)
                        }
                        assertEquals("Grant while cancelling pending resume", 1, grants.get())
                    } else if (command != Command.RECEIVER) {
                        sendSystemCommand(app, command, detached.positionMs, ::sameRow)
                        if (command == Command.SYSTEM_PLAY) {
                            val replay = await("system play waiting for network") {
                                waiting(it) || it.failed != null || grants.get() > 1 || it.playing
                            }
                            assertEquals("System play requested a grant before validation", 1, grants.get())
                            assertTrue("System play did not retain the paused row", waiting(replay))
                        }
                        assertTrue("System command consumed an unverified route", withTimeoutOrNull(450) {
                            Playback.state.first {
                                if (command == Command.SYSTEM_PLAY) !waiting(it) else !remainsPaused(it)
                            }
                        } == null)
                        assertEquals("Unexpected grant on an unverified route", 1, grants.get())
                    }
                    val start = SystemClock.elapsedRealtime()
                    withContext(Dispatchers.Main) {
                        requireOffline()
                        validated = true
                        // A first grant is allowed on a verified but congested link. An
                        // additional recovery request would still be held back here.
                        val first = checkNotNull(route)
                        val congested = outcome == Outcome.FIRST_GRANT && cancelWith == null
                        first.capabilities(token, online = true, unmetered = true,
                            suspended = false, congested = congested)
                        check(first.allowsPlayback(false) && first.allowsPlayback(true) == !congested)
                    }
                    suspend fun verifyFailure(expectedCalls: Int) {
                        val failed = await("manual retry available") { it.failed != null || it.playing }
                        assertTrue(sameQueue(failed) && failed.failed == song && failed.pending == null)
                        assertTrue(!failed.playWhenReady && !failed.playing && failed.positionMs == detached.positionMs)
                        assertNull("Unexpected playback after failure", withTimeoutOrNull(1_050) {
                            Playback.state.first { it.playWhenReady || it.playing || it.pending != null }
                        })
                        assertEquals("Unexpected extra grant", expectedCalls, grants.get())
                    }
                    if (cancelWith != null) {
                        // The route now admits even a recovery request. Neither the old waiter nor
                        // a delayed tap may restart the song, including after idle session teardown.
                        assertNull("Network validation overrode fallback pause", withTimeoutOrNull(1_100) {
                            Playback.state.first { !remainsPaused(it) || it.sessionActive }
                        })
                        assertEquals("Grant after fallback pause", 1, grants.get())
                    } else if (held != null) {
                        withTimeout(5_000) { held.started.await() }
                        fun resolving(s: PlaybackState) = sameRow(s) && s.pending == song && s.playWhenReady &&
                            !s.playing && s.failed == null && s.positionMs == detached.positionMs &&
                            s.loadStage == PlaybackLoadStage.RESOLVING
                        val staged = PlaybackService::class.java.getDeclaredField("staged").apply { isAccessible = true }
                        val candidate = withContext(Dispatchers.Main) {
                            check(resolving(Playback.state.value) && Playback.hasResumeTarget())
                            checkNotNull(staged.get(checkNotNull(owner())))
                        }
                        deliver(KeyEvent.KEYCODE_MEDIA_PLAY)
                        assertNull("Repeated PLAY changed the pending grant", withTimeoutOrNull(450) {
                            Playback.state.first { !resolving(it) }
                        })
                        assertEquals("Repeated PLAY duplicated the first grant", 2, grants.get())
                        val cancelled = withContext(Dispatchers.Main) {
                            val service = checkNotNull(owner())
                            assertSame("Repeated PLAY replaced the resolver", candidate, staged.get(service))
                            deliver(checkNotNull(cancelDuringGrant))
                            Playback.state.value
                        }
                        held.release.complete(Unit)
                        withTimeout(3_000) { held.returned.await() }
                        assertTrue("Key $cancelDuringGrant did not cancel the pending grant: " +
                            "stage=${cancelled.loadStage} requested=${cancelled.playWhenReady} " +
                            "pending=${cancelled.pending != null} position=${cancelled.positionMs}",
                            sameRow(cancelled) && remainsPaused(cancelled) && !cancelled.sessionActive)
                        assertNull("Late grant overrode headset pause", withTimeoutOrNull(1_100) {
                            Playback.state.first { !remainsPaused(it) || it.sessionActive }
                        })
                        assertEquals(2, grants.get())

                        // Idle teardown may retire the turn. A fresh PLAY must still own the
                        // same paused queue and checkpoint and wait for its own valid route.
                        withContext(Dispatchers.Main) {
                            check(Playback.hasResumeTarget())
                            checkNotNull(route).lost(token)
                        }
                        deliver(KeyEvent.KEYCODE_MEDIA_PLAY)
                        val manual = await("explicit resume after grant cancellation") {
                            it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null ||
                                it.playing || grants.get() > 2
                        }
                        assertTrue(sameQueue(manual) && manual.positionMs == detached.positionMs &&
                            manual.pending == song && manual.playWhenReady && !manual.playing &&
                            manual.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK && manual.failed == null)
                        assertEquals(2, grants.get())
                        val manualStart = SystemClock.elapsedRealtime()
                        withContext(Dispatchers.Main) {
                            requireOffline()
                            val fresh = offlineRoute()
                            route = fresh
                            fresh.available(replacement)
                            fresh.access(replacement, denied = false)
                            replacementValidated = true
                            fresh.capabilities(replacement, online = true, unmetered = true,
                                suspended = false, congested = false)
                        }
                        verifyAdvance(manualStart, detached.positionMs) {
                            sameQueue(it) && it.playbackTurn == manual.playbackTurn
                        }
                        assertEquals("Explicit PLAY must resolve exactly once", 3, grants.get())
                    } else if (command == Command.SYSTEM_PREPARE) {
                        // Validation is not a play command. The idle session may now retire.
                        assertTrue("Prepare alone started a pending selection or playback", withTimeoutOrNull(1_050) {
                            Playback.state.first { !remainsPaused(it) }
                        } == null)
                        assertEquals("Prepare alone requested an online grant", 1, grants.get())
                    } else if (outcome == Outcome.HTTP_FAILURE) {
                        verifyFailure(2)
                    } else if (outcome == Outcome.FIRST_GRANT) {
                        verifyAdvance(start, detached.positionMs, ::sameRow)
                        assertEquals("Expected one initial and one resume grant", 2, grants.get())
                    } else {
                        assertEquals("Retry ran before queued route loss", 2, withTimeout(5_000) { grantsAtLoss.await() })
                        val retry = await("route loss after reset") { waiting(it) || it.failed != null || !it.playWhenReady }
                        assertTrue("Receiver abandoned the paused row after the first reset, stage=${retry.loadStage} " +
                            "failed=${retry.failed != null} grants=${grants.get()}", waiting(retry))
                        withContext(Dispatchers.Main) {
                            val next = checkNotNull(route)
                            next.available(replacement)
                            next.access(replacement, denied = false)
                            check(!next.allowsPlayback(true))
                        }
                        assertTrue("Unverified replacement woke playback", withTimeoutOrNull(450) {
                            Playback.state.first { !waiting(it) }
                        } == null)
                        assertEquals(2, grants.get())
                        if (outcome == Outcome.PAUSE) {
                            withContext(Dispatchers.Main) {
                                check(waiting(Playback.state.value))
                                Playback.toggle()
                            }
                            val cancelled = await("cancel retry") { !it.playWhenReady && !it.playing && it.pending == null }
                            assertTrue(sameQueue(cancelled) && cancelled.positionMs == detached.positionMs &&
                                cancelled.loadStage == null && cancelled.failed == null)
                        }
                        val retryStart = SystemClock.elapsedRealtime()
                        withContext(Dispatchers.Main) {
                            requireOffline()
                            replacementValidated = true
                            val next = checkNotNull(route)
                            next.capabilities(replacement, online = true, unmetered = true,
                                suspended = false, congested = false)
                            check(next.allowsPlayback(true))
                        }
                        if (outcome == Outcome.PAUSE) {
                            // Idle release can retire the turn, but cannot replace the paused row.
                            assertTrue("Restoring the route overrode pause", withTimeoutOrNull(1_100) {
                                Playback.state.first {
                                    !sameQueue(it) || it.positionMs != detached.positionMs || it.playWhenReady ||
                                        it.playing || it.pending != null || it.loadStage != null || it.failed != null
                                }
                            } == null)
                            assertEquals("Grant after explicit pause", 2, grants.get())
                        } else if (outcome == Outcome.RESET_TWICE) {
                            verifyFailure(3)
                        } else {
                            verifyAdvance(retryStart, detached.positionMs, ::sameRow)
                            assertEquals("Expected exactly one retry on the new route", 3, grants.get())
                            if (outcome == Outcome.STREAM_AFTER_RETRY) {
                                verifyStreamRepair(checkNotNull(route), replacement, grants, ::sameRow)
                            }
                        }
                    }
                    assertFalse(PlaybackDisplay.visible.value)
                    requireOffline()
                } finally {
                    held?.release?.complete(Unit)
                    try {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        withContext(Dispatchers.Main) {
                            route?.lost(token)
                            route?.lost(replacement)
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore pair") {
                                    it.playing && it.currentIndex == initial.currentIndex && it.queue == initial.queue &&
                                        it.upcoming.isEmpty() && it.pending == null && !it.localMatch
                                }
                                Playback.toggle()
                                await("restore pause") { !it.playing && !it.playWhenReady }
                                Playback.seek(initial.positionMs)
                                await("restore position") { it.positionMs == initial.positionMs }
                                delay(350)
                            }
                        }
                    } finally {
                        withContext(Dispatchers.Main) {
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
                requireOffline()
            }
        }
    }
}
