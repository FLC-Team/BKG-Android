package cn.flc.bk.player

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState as SystemState
import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.os.BundleCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException

/** Exercise both an attached paused service and one retired without killing the
 * instrumentation process. System dispatch requires the isolated silent peer.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class LastPlayedDeviceTest {
    private suspend fun await(label: String, predicate: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(8_000) { Playback.state.first(predicate) } ?: run {
            val s = Playback.state.value
            error("$label index=${s.currentIndex} position=${s.positionMs} playing=${s.playing} " +
                "requested=${s.playWhenReady} session=${s.sessionActive} failed=${s.failed != null}")
        }

    private fun owner(): PlaybackService? {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService?)?.also { check(Playback.isCurrent(it)) }
    }

    private enum class Trigger { AFTER_REMOVAL, LIVE_HEADSET, LIVE_PLAY, LIVE_RECEIVER, SYSTEM_CARD, TILE }
    private enum class FadePause { ZERO_GAIN, POSITIVE_GAIN }

    /** Wait for the framework to expose the silent selection, not the earlier song.
     * Only address the token on this app's own published media notification.
     */
    private suspend fun pausedController(app: Application, selected: Track): MediaController = withTimeout(8_000) {
        val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
        fun published(): MediaController? {
            for (posted in manager.activeNotifications) {
                if (posted.packageName != app.packageName) continue
                val extras = posted.notification.extras
                if (extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() != selected.title) continue
                val token = BundleCompat.getParcelable(extras, Notification.EXTRA_MEDIA_SESSION,
                    MediaSession.Token::class.java) ?: continue
                val controller = MediaController(app, token)
                if (controller.playbackState?.state == SystemState.STATE_PAUSED &&
                    controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == selected.title) return controller
            }
            return null
        }
        var result = published()
        while (result == null) {
            delay(50)
            result = published()
        }
        result
    }

    @Test fun headsetPlayResumesLastHeardRowAfterSilentSelection() = exercise(removeOriginal = false)

    @Test fun headsetPlayNeverRestoresARemovedRowOrStartsTheSilentSelection() = exercise(removeOriginal = true)

    @Test fun liveHeadsetHookRestoresHeardRowInsteadOfSilentSelection() =
        exercise(removeOriginal = false, trigger = Trigger.LIVE_HEADSET)

    @Test fun headsetResumesOriginalWhenNextDeckPausesAtZeroGain() =
        exercise(removeOriginal = false, trigger = Trigger.LIVE_HEADSET, fade = FadePause.ZERO_GAIN)

    @Test fun headsetKeepsNextDeckOnceFadeBecomesAudible() =
        exercise(removeOriginal = false, trigger = Trigger.LIVE_HEADSET, fade = FadePause.POSITIVE_GAIN)

    @Test fun liveHardwarePlayRestoresHeardRowInsteadOfSilentSelection() =
        exercise(removeOriginal = false, trigger = Trigger.LIVE_PLAY)

    @Test fun liveReceiverPlayRestoresHeardRowInsteadOfSilentSelection() =
        exercise(removeOriginal = false, trigger = Trigger.LIVE_RECEIVER)

    @Test fun targetedSystemPlayKeepsSilentSelectionAndItsOwnClock() =
        exercise(removeOriginal = false, trigger = Trigger.SYSTEM_CARD)

    @Test fun tileRestoresLastHeardClockWithoutAnActiveSession() =
        exercise(removeOriginal = false, trigger = Trigger.TILE)

    @Test fun tileCancelsOfflineResumeAndCannotReplayRemovedTarget() =
        catalogueResume(cancel = true, tile = true)

    @Test fun headsetHookCancelsOfflineLastHeardResumeWithoutReplacingSilentSelection() =
        catalogueResume(cancel = true)

    @Test fun activeHeadsetResumeCanBeCancelledWithoutStartingTheSilentDecoder() =
        catalogueResume(cancel = true, attached = true)

    @Test fun verifiedNetworkResumesHeardClockAfterOneEarlyConnectionReset() =
        catalogueResume(cancel = false)

    /** Both cases start with the same verified WAV. A late network callback can
     * wake only the surviving request, never one cancelled by a second key.
     */
    @Suppress("UNCHECKED_CAST")
    private fun catalogueResume(cancel: Boolean, attached: Boolean = false, tile: Boolean = false) {
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        fun requireOffline() {
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
        }
        fun deliver(code: Int) {
            requireOffline()
            val now = SystemClock.uptimeMillis()
            val intent = Intent(app, ResumeButtonReceiver::class.java)
                .setAction(Intent.ACTION_MEDIA_BUTTON)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
            ResumeButtonReceiver().onReceive(app, intent)
        }
        requireOffline()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking(Dispatchers.Main) {
                val initial = await("restore silent pair") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                check(Catalog.prefs.queueRestore() == QueueRestore.FULL)
                check(owner() == null)
                val file = checkNotNull(initial.current?.uri)
                val heard = Track("kg::999999999998:1", "合成恢复", audioId = "999999999998",
                    albumId = "1", durationMs = 90_000)
                val silent = initial.queue.single { it != initial.current }
                val queue = listOf(heard, silent)
                val grants = AtomicInteger()
                val token = Any()
                var route: PreloadRoute<Any>? = null
                try {
                    Playback.initialize(app) { target, _, fresh ->
                        requireOffline()
                        check(target == heard && session.isCurrentSession())
                        when (grants.incrementAndGet()) {
                            1 -> check(!fresh)
                            2 -> {
                                check(!cancel && !fresh && route?.allowsPlayback(false) == true)
                                throw IllegalStateException("模拟首取连接中断", ApiException.PlaybackConnectionInterrupted())
                            }
                            3 -> check(!cancel && fresh && route?.allowsPlayback(true) == true)
                            else -> error("Unexpected grant")
                        }
                        PlaybackSource(file, localMatch = true)
                    }
                    Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                    Playback.playAll(queue)
                    await("initial catalogue playback") {
                        it.current == heard && it.playing && it.localMatch && it.positionMs >= 350L
                    }
                    Playback.toggle()
                    await("pause catalogue row") { !it.playing && !it.playWhenReady && it.pending == null }
                    Playback.seek(8_000)
                    await("catalogue checkpoint") {
                        it.current == heard && it.positionMs == 8_000L && !it.playing && !it.playWhenReady
                    }
                    Playback.next()
                    Playback.toggle()
                    val selected = await("confirm silent local selection") {
                        it.current == silent && it.pending == null && it.sessionActive
                    }
                    assertFalse(selected.playing || selected.playWhenReady || selected.localMatch)
                    assertEquals(0L, selected.positionMs)
                    // Distinguish B's paused position from both the 8s fallback and a reset to zero.
                    Playback.seek(2_300)
                    fun retainsSelection(s: PlaybackState) = s.queue == queue && s.current == silent &&
                        s.currentIndex == 1 && s.positionMs == 2_300L && s.upcoming.isEmpty() && !s.playing &&
                        s.failed == null && !s.localMatch
                    fun paused(s: PlaybackState) = retainsSelection(s) && !s.playWhenReady &&
                        s.pending == null && s.loadStage == null
                    await("silent checkpoint", ::paused)
                    withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    assertTrue(paused(Playback.state.value))
                    val live = if (attached) pausedController(app, silent) else null
                    if (!attached) checkNotNull(owner()).onTaskRemoved(Intent(app, MainActivity::class.java))
                    val before = Playback.state.value
                    check((owner() != null) == attached && !Playback.waitingForService() && Playback.hasResumeTarget())
                    assertTrue(paused(before) && before.sessionActive == attached)
                    assertNull("The silent selection must not inherit a resume card", Playback.recentPlayback())
                    assertEquals(1, grants.get())

                    val resume = if (tile) checkNotNull(Playback.tileCommand()) else null
                    if (resume == null) deliver(KeyEvent.KEYCODE_MEDIA_PLAY)
                    else assertTrue("Tile did not request the last heard song", Playback.executeTile(app, resume))
                    fun waiting(s: PlaybackState) = retainsSelection(s) && s.pending == heard &&
                        s.playWhenReady && s.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK &&
                        !s.changingQuality && s.playbackTurn == before.playbackTurn && s.seekRevision == before.seekRevision
                    val pending = await("offline fallback") {
                        it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || !retainsSelection(it) || grants.get() > 1
                    }
                    assertTrue("Last heard must be pending, not confirmed", waiting(pending))
                    val monitor = PlaybackService::class.java.getDeclaredField("monitor")
                        .apply { isAccessible = true }.get(checkNotNull(owner())) as PreloadMonitor
                    val offline = checkNotNull(monitor.playbackRoute) as PreloadRoute<Any>
                    route = offline
                    check(!offline.allowsPlayback(false))
                    // A repeated PLAY must not start B behind the pending A.
                    live?.transportControls?.play()
                    if (resume != null) {
                        assertFalse("An old play command cancelled the wait", Playback.executeTile(app, resume))
                    }
                    assertNull("Network wait replaced the silent selection", withTimeoutOrNull(450) {
                        Playback.state.first { !waiting(it) }
                    })
                    assertEquals(1, grants.get())
                    if (cancel) {
                        if (tile) {
                            val stopWaiting = checkNotNull(Playback.tileCommand())
                            assertTrue("Tile failed to cancel pending A", Playback.executeTile(app, stopWaiting))
                        } else deliver(KeyEvent.KEYCODE_HEADSETHOOK)
                        val cancelled = await("cancelled fallback") {
                            !it.playWhenReady || !retainsSelection(it) || grants.get() > 1
                        }
                        assertTrue(paused(cancelled) && cancelled.sessionActive == attached)
                        assertEquals(before.playbackTurn, cancelled.playbackTurn)
                        assertEquals(before.seekRevision, cancelled.seekRevision)
                    }
                    offline.available(token)
                    offline.access(token, denied = false)
                    if (!cancel) {
                        deliver(KeyEvent.KEYCODE_MEDIA_PLAY)
                        delay(250)
                        assertTrue(waiting(Playback.state.value))
                        assertEquals(1, grants.get())
                    }
                    val validated = SystemClock.elapsedRealtime()
                    offline.capabilities(token, online = true, unmetered = true, suspended = false, congested = false)
                    check(offline.allowsPlayback(true))
                    if (cancel) {
                        assertNull("Late validation revived the cancelled request", withTimeoutOrNull(1_100) {
                            Playback.state.first { !paused(it) || it.sessionActive != attached }
                        })
                        assertEquals("Only the first playback may resolve", 1, grants.get())
                        if (tile) {
                            // Capture an actionable command with no service, then edit the queue
                            // in the foreground. Losing A must not retarget the old command to B.
                            withTimeout(3_000) {
                                while (owner() != null || Playback.waitingForService()) delay(50)
                            }
                            assertTrue(paused(Playback.state.value))
                            val old = checkNotNull(Playback.tileCommand())
                            withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                            Playback.remove(0)
                            await("remove the heard row") { it.queue == listOf(silent) && it.current == silent }
                            withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                            withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                            owner()?.onTaskRemoved(Intent(app, MainActivity::class.java))
                            check(owner() == null && !Playback.waitingForService())
                            assertNull("Unheard B became a tile target", Playback.tileCommand())
                            assertFalse("Tile accepted a removed target", Playback.executeTile(app, old))
                            assertNull("The stale command started playback", withTimeoutOrNull(1_100) {
                                Playback.state.first {
                                    it.current != silent || it.queue != listOf(silent) || it.positionMs != 2_300L ||
                                        it.playWhenReady || it.playing || it.pending != null || it.sessionActive ||
                                        it.failed != null
                                }
                            })
                            assertEquals(1, grants.get())
                            check(owner() == null && !Playback.waitingForService())
                        }
                    } else {
                        val playing = await("resume through a fresh connection") { it.playing || it.failed != null }
                        assertTrue(playing.playing && playing.current == heard && playing.currentIndex == 0 &&
                            playing.pending == null && playing.failed == null && playing.queue == queue)
                        assertNotEquals(before.playbackTurn, playing.playbackTurn)
                        val elapsed = SystemClock.elapsedRealtime() - validated
                        assertTrue(playing.positionMs in 7_800L..(8_500L + elapsed))
                        assertEquals(3, grants.get())
                        val advanced = await("heard clock advances") { it.positionMs >= playing.positionMs + 350L }
                        assertTrue(advanced.current == heard && advanced.playing &&
                            advanced.playbackTurn == playing.playbackTurn)
                    }
                    assertFalse(PlaybackDisplay.visible.value)
                    requireOffline()
                } finally {
                    withContext(NonCancellable) {
                        try {
                            route?.lost(token)
                            withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore silent pair") {
                                    it.queue == initial.queue && it.currentIndex == initial.currentIndex &&
                                        it.pending == null && it.upcoming.isEmpty() && it.playing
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
                assertTrue(restored.queue == initial.queue && restored.currentIndex == initial.currentIndex &&
                    restored.upcoming == initial.upcoming && restored.positionMs == initial.positionMs)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
                assertEquals(if (cancel) 1 else 3, grants.get())
            }
        }
    }

    /** Observe the first playing callback on the main thread, inside the real fade.
     * isPlaying alone cannot distinguish a silent decoder from one with positive gain.
     * Return the possible range for the outgoing clock while the next WAV prepared.
     */
    private suspend fun pauseInFade(next: Track, checkpoint: Long, at: FadePause): LongRange =
        withContext(Dispatchers.Main.immediate) {
            val service = checkNotNull(owner())
            val active = PlaybackService::class.java.getDeclaredField("active").apply { isAccessible = true }
            fun deck() = active.get(service) as ExoPlayer
            Playback.seek(checkpoint)
            val original = await("first deck advancing after seek") {
                it.playing && it.positionMs > checkpoint && deck().volume > 0f
            }
            val start = SystemClock.elapsedRealtime()
            val position = deck().currentPosition
            Playback.next()
            val accepted = await("second deck playing at $at") {
                it.current == next && it.pending == null && it.playing &&
                    (at == FadePause.ZERO_GAIN || deck().volume > 0f)
            }
            val gain = deck().volume
            val elapsed = SystemClock.elapsedRealtime() - start
            Playback.toggle()
            assertEquals("Missed $at, gain=$gain", at == FadePause.POSITIVE_GAIN, gain > 0f)
            assertTrue(accepted.playWhenReady && accepted.playbackTurn != original.playbackTurn)
            val paused = await("second deck paused after $at") {
                it.current == next && it.pending == null && !it.playing && !it.playWhenReady
            }
            assertTrue(paused.sessionActive && paused.failed == null)
            assertEquals(accepted.playbackTurn, paused.playbackTurn)
            position..(position + elapsed)
        }

    private suspend fun guestCommand(command: String) = withContext(Dispatchers.IO) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
    }

    /** Only dispatch if Android selected BK and the other session is our paused
     * emulator fixture. The media command itself must not name a recipient.
     */
    private suspend fun checkSleepingPair(app: Application) {
        check(!app.getSystemService(PowerManager::class.java)!!.isInteractive)
        val sessions = guestCommand("dumpsys media_session")
        check("Sessions Stack - have 2 sessions:" in sessions)
        check("Media button session is ${app.packageName}/" in sessions) { "Android did not select BK" }
        check("cn.flc.bk.peerprobe/BKPeer/" in sessions)
        val peer = sessions.substringAfter("package=cn.flc.bk.peerprobe", "").substringBefore("package=")
        check("state=PlaybackState {state=PAUSED(2)" in peer) { "Expected the paused silent peer" }
    }

    private fun exercise(
        removeOriginal: Boolean, trigger: Trigger = Trigger.AFTER_REMOVAL, fade: FadePause? = null
    ) {
        SilentPair.requireEmulator()
        val systemKey = InstrumentationRegistry.getArguments().getString("mediaButtonFixture") == "peer-sleep"
        if (systemKey) check(trigger == Trigger.LIVE_HEADSET && fade != null)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        fun requireOffline() {
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
        }
        requireOffline()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await("restore silent pair") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                check(Catalog.prefs.queueRestore() == QueueRestore.FULL)
                val heard = checkNotNull(initial.current)
                val silent = initial.queue.single { it != heard }
                val expected = if (removeOriginal) listOf(silent) else initial.queue
                val checkpoint = 8_000L
                var heardPosition = checkpoint..checkpoint
                val attached = trigger != Trigger.AFTER_REMOVAL && trigger != Trigger.TILE
                val selectedPosition = if (trigger == Trigger.AFTER_REMOVAL) 0L else 2_300L
                var wakeOnExit = false
                val grants = AtomicInteger()
                withContext(Dispatchers.Main) { check(owner() == null) }
                val silentStarted = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    Playback.state.first { it.current == silent && it.playing }
                }
                try {
                    withContext(Dispatchers.Main) {
                        Playback.initialize(app) { _, _, _ ->
                            grants.incrementAndGet()
                            error("Local fixture must not request a grant")
                        }
                        Playback.setOptions(preload = false, smooth = fade != null, skipTrailingSilence = false)
                        Playback.playAll(initial.queue, initial.currentIndex)
                        await("first row actually played") {
                            it.current == heard && it.playing && it.playWhenReady && it.positionMs >= 350
                        }
                        check(Playback.hasResumeTarget())
                        if (fade != null) {
                            heardPosition = pauseInFade(silent, checkpoint, fade)
                        } else {
                            Playback.toggle()
                            await("pause original") { !it.playing && !it.playWhenReady && it.pending == null }
                            Playback.seek(checkpoint)
                            val paused = await("paused checkpoint") {
                                it.current == heard && !it.playing && !it.playWhenReady && it.positionMs == checkpoint
                            }
                            // Neither an idle wait nor an Activity callback may slip between the
                            // commands. The new deck should reach READY with a newer pause intent.
                            Playback.next()
                            Playback.toggle()
                            val pending = Playback.state.value
                            assertTrue(pending.current == heard && pending.pending == silent &&
                                !pending.playing && !pending.playWhenReady)
                            val accepted = await("silent selection confirmed") {
                                it.current == silent && it.pending == null && it.sessionActive
                            }
                            assertTrue(accepted.playbackTurn != paused.playbackTurn && accepted.failed == null)
                            assertFalse(accepted.playing || accepted.playWhenReady)
                            assertEquals(0L, accepted.positionMs)
                        }
                        if (selectedPosition > 0) Playback.seek(selectedPosition)
                        if (removeOriginal) Playback.remove(initial.currentIndex)
                        await("retained selection") {
                            it.queue == expected && it.current == silent && it.positionMs == selectedPosition &&
                                !it.playing && !it.playWhenReady && it.pending == null
                        }
                    }
                    val pausedOwner = withContext(Dispatchers.Main) { checkNotNull(owner()) }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    assertNull("Silent selection started in the background", withTimeoutOrNull(450) {
                        Playback.state.first {
                            it.playing || it.playWhenReady || it.pending != null || it.current != silent ||
                                it.positionMs != selectedPosition || it.queue != expected || it.failed != null
                        }
                    })
                    val controller = if (attached && trigger != Trigger.LIVE_RECEIVER)
                        pausedController(app, silent) else null
                    if (systemKey) {
                        val power = checkNotNull(app.getSystemService(PowerManager::class.java))
                        check(power.isInteractive)
                        wakeOnExit = true
                        guestCommand("input keyevent KEYCODE_SLEEP")
                        withTimeout(3_000) { while (power.isInteractive) delay(50) }
                        checkSleepingPair(app)
                    }
                    val sent = withContext(Dispatchers.Main) {
                        requireOffline()
                        check(session.isCurrentSession())
                        assertSame(pausedOwner, owner())
                        if (fade == null)
                            assertFalse("Silent selection played before the button", silentStarted.isCompleted)
                        if (!attached) {
                            pausedOwner.onTaskRemoved(Intent(app, MainActivity::class.java))
                            check(owner() == null && !Playback.waitingForService())
                        }
                        val before = Playback.state.value
                        assertTrue(before.queue == expected && before.pending == null && before.current == silent)
                        assertFalse(before.playing || before.playWhenReady)
                        assertEquals(attached, before.sessionActive)
                        assertEquals(selectedPosition, before.positionMs)
                        if (!removeOriginal) check(Playback.hasResumeTarget())
                        val now = SystemClock.uptimeMillis()
                        val start = SystemClock.elapsedRealtime()
                        if (systemKey) {
                            guestCommand("cmd media_session dispatch headsethook")
                            return@withContext start
                        }
                        when (trigger) {
                            Trigger.LIVE_HEADSET, Trigger.LIVE_PLAY -> {
                                val target = checkNotNull(controller)
                                val code = if (trigger == Trigger.LIVE_PLAY) KeyEvent.KEYCODE_MEDIA_PLAY else KeyEvent.KEYCODE_HEADSETHOOK
                                assertTrue(target.dispatchMediaButtonEvent(
                                    KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0)))
                                target.dispatchMediaButtonEvent(KeyEvent(now, SystemClock.uptimeMillis(),
                                    KeyEvent.ACTION_UP, code, 0))
                            }
                            Trigger.SYSTEM_CARD -> checkNotNull(controller).transportControls.play()
                            Trigger.TILE -> {
                                val command = checkNotNull(Playback.tileCommand())
                                assertTrue("Tile did not accept the last heard row", Playback.executeTile(app, command))
                            }
                            Trigger.AFTER_REMOVAL, Trigger.LIVE_RECEIVER -> {
                                val event = Intent(app, ResumeButtonReceiver::class.java)
                                    .setAction(Intent.ACTION_MEDIA_BUTTON)
                                    .putExtra(Intent.EXTRA_KEY_EVENT,
                                        KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                                ResumeButtonReceiver().onReceive(app, event)
                            }
                        }
                        start
                    }
                    if (removeOriginal) {
                        assertNull("Removed source or unplayed selection resumed", withTimeoutOrNull(2_000) {
                            Playback.state.first {
                                it.queue != expected || it.current != silent || it.positionMs != 0L ||
                                    it.playing || it.playWhenReady || it.pending != null || it.failed != null
                            }
                        })
                    } else {
                        val targeted = trigger == Trigger.SYSTEM_CARD || fade == FadePause.POSITIVE_GAIN
                        val expectedRow = if (targeted) silent else heard
                        val expectedPosition = if (targeted) selectedPosition..selectedPosition else heardPosition
                        val resumed = await("playback after $trigger") { it.playing || it.failed != null }
                        assertEquals("Wrong headset row after $trigger, fade=$fade, position=${resumed.positionMs}",
                            initial.queue.indexOf(expectedRow), resumed.currentIndex)
                        assertTrue(resumed.playing && resumed.playWhenReady && resumed.pending == null &&
                            resumed.failed == null && resumed.current == expectedRow && resumed.queue == expected &&
                            resumed.upcoming == initial.upcoming)
                        val elapsed = SystemClock.elapsedRealtime() - sent
                        assertTrue("Wrong resume position ${resumed.positionMs}",
                            resumed.positionMs in (expectedPosition.first - 200)..(expectedPosition.last + elapsed + 500))
                        val advanced = await("background progress after $trigger") {
                            it.playing && it.current == expectedRow && it.positionMs >= resumed.positionMs + 350
                        }
                        assertEquals(resumed.playbackTurn, advanced.playbackTurn)
                        if (systemKey) checkSleepingPair(app)
                        if (attached) withContext(Dispatchers.Main) { assertSame(pausedOwner, owner()) }
                    }
                    assertFalse(PlaybackDisplay.visible.value)
                    if (trigger != Trigger.SYSTEM_CARD && fade == null)
                        assertFalse("The second row must never start", silentStarted.isCompleted)
                    assertEquals(0, grants.get())
                    requireOffline()
                } finally {
                    silentStarted.cancelAndJoin()
                    try {
                        if (wakeOnExit) {
                            guestCommand("input keyevent KEYCODE_WAKEUP")
                            val power = checkNotNull(app.getSystemService(PowerManager::class.java))
                            withTimeout(3_000) { while (!power.isInteractive) delay(50) }
                        }
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        withContext(Dispatchers.Main) {
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore pair") {
                                    it.current == heard && it.currentIndex == initial.currentIndex &&
                                        it.queue == initial.queue && it.upcoming.isEmpty() && it.pending == null && it.playing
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
                assertEquals(initial.mode, restored.mode)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
                assertEquals(0, grants.get())
                requireOffline()
            }
        }
    }
}
