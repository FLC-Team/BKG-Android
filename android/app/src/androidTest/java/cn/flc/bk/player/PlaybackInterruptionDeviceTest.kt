package cn.flc.bk.player

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState as SystemState
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.os.BundleCompat
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import cn.flc.bk.publicMediaLabel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Target only our own notification's framework session. Never dispatch global keys or adjust volume. */
@RunWith(AndroidJUnit4::class)
class PlaybackInterruptionDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** The framework still reports our own service. A PAUSED notification alone
     * cannot tell whether the OS may freeze it before a focus callback arrives.
     */
    @Suppress("DEPRECATION")
    private fun foregroundPlayback(): Boolean =
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getRunningServices(32)
            .any { it.service.className == PlaybackService::class.java.name && it.foreground }

    private fun token(notification: Notification) = BundleCompat.getParcelable(
        notification.extras, Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java
    )

    private fun notification(): Notification? = context.getSystemService(NotificationManager::class.java)!!
        .activeNotifications.firstOrNull { it.packageName == context.packageName && token(it.notification) != null }
        ?.notification

    /** The service flow, framework state and posted notification arrive on different message queues. */
    private suspend fun await(label: String, condition: (PlaybackState) -> Boolean) {
        val ready = withTimeoutOrNull(8_000) {
            while (!condition(Playback.state.value)) delay(50)
            true
        }
        if (ready != true) {
            val s = Playback.state.value
            error("$label: index=${s.currentIndex}, playing=${s.playing}, requested=${s.playWhenReady}, " +
                "interrupted=${s.interrupted}, pending=${s.pending != null}, notification=${notification() != null}")
        }
    }

    private suspend fun MediaController.confirmed(track: Track, playing: Boolean, interrupted: Boolean = false) {
        val expected = if (playing) SystemState.STATE_PLAYING else SystemState.STATE_PAUSED
        try {
            await("confirmed system playback $expected, interruption=$interrupted") {
                it.current == track && it.pending == null && it.failed == null && it.playing == playing &&
                    it.playWhenReady == (playing || interrupted) && it.interrupted == interrupted &&
                    playbackState?.state == expected &&
                    metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == track.title &&
                    notification()?.let { posted ->
                        token(posted) == sessionToken &&
                            posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == track.title &&
                            posted.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty() ==
                            track.artist.publicMediaLabel().orEmpty()
                    } == true
            }
        } catch (timeout: IllegalStateException) {
            val state = Playback.state.value
            val media = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == track.title
            val posted = notification()?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == track.title
            throw AssertionError("Expected index=${state.queue.indexOf(track)}, " +
                "system=${playbackState?.state}, metadataMatch=$media, notificationMatch=$posted, " +
                "failed=${state.failed != null}, sameSession=${notification()?.let(::token) == sessionToken}", timeout)
        }
    }

    /** ExoPlayer's last audio buffer can settle after the first PAUSED callback.
     * Anchor the stopped clock with a system seek and require its exact acknowledgement
     * so the next command cannot hide a rewind, seek, replacement or unintended resume.
     */
    private suspend fun MediaController.anchorInterruption(track: Track) {
        confirmed(track, playing = false, interrupted = true)
        val paused = Playback.state.value
        transportControls.seekTo(4_500L)
        await("interrupted seek") { state ->
            assertTrue(state.sessionActive && state.interrupted && state.playWhenReady)
            assertFalse(state.playing)
            assertEquals(paused.playbackTurn, state.playbackTurn)
            state.current == track && state.seekRevision == paused.seekRevision + 1 && state.positionMs == 4_500L
        }
        confirmed(track, playing = false, interrupted = true)
    }

    private fun MediaController.press(code: Int) {
        assertTrue(dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
        dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** A second focus client takes the requested focus without starting another audio stream. */
    private suspend fun interrupt(
        gain: Int = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
        onChange: (Int) -> Unit = {},
        block: suspend () -> Unit
    ) {
        val audio = checkNotNull(context.getSystemService(AudioManager::class.java))
        val request = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { onChange(it) }
            .build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(request))
            block()
        } finally {
            audio.abandonAudioFocusRequest(request)
        }
    }

    private suspend fun staysPaused(track: Track) {
        assertNull("unexpected resume after focus returned", withTimeoutOrNull(850) {
            Playback.state.first { it.playing || it.playWhenReady || it.interrupted || it.current != track }
        })
    }

    /** Read only this activity's merged Compose semantics. Exercise the same action a reader invokes. */
    private suspend fun cancelFromReader(scenario: ActivityScenario<MainActivity>) {
        await("accessible interruption action") { state ->
            check(state.interrupted)
            var clicked = false
            scenario.onActivity { activity ->
                val buttons = mutableListOf<SemanticsNode>()
                fun visit(node: SemanticsNode) {
                    if (node.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("取消自动恢复")) {
                        buttons.add(node)
                    }
                    node.children.forEach(::visit)
                }
                activity.window.decorView.allViews.filterIsInstance<RootForTest>().forEach {
                    visit(it.semanticsOwner.rootSemanticsNode)
                }
                if (buttons.isNotEmpty()) {
                    val config = buttons.single().config
                    assertEquals("音频中断，结束后将自动恢复播放", config[SemanticsProperties.StateDescription])
                    clicked = checkNotNull(config[SemanticsActions.OnClick].action).invoke()
                }
            }
            clicked
        }
    }

    /** Invoke AndroidX's receiver entry point, without targeting the notification
     * controller. It can be used as a fallback even while the old session lives.
     */
    @Test fun aReceiverPlayWhileTheServiceIsStillPausedUsesTheExistingTurn() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                await("loaded pair") { it.queue.size == 2 }
                val initial = Playback.state.value
                SilentPair.verify(initial)
                val track = checkNotNull(initial.current)
                suspend fun deliver(code: Int, action: Int = KeyEvent.ACTION_DOWN) = withContext(Dispatchers.Main) {
                    val event = Intent(context, ResumeButtonReceiver::class.java)
                        .setAction(Intent.ACTION_MEDIA_BUTTON)
                        .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, code))
                    ResumeButtonReceiver().onReceive(context, event)
                }
                try {
                    withContext(Dispatchers.Main) {
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                    }
                    await("live notification") { it.current == track && it.playing && notification() != null }
                    val controller = MediaController(context, checkNotNull(token(checkNotNull(notification()))))
                    controller.confirmed(track, playing = true)
                    controller.transportControls.seekTo(5_000L)
                    await("confirmed position") { it.positionMs in 5_150L..8_000L && it.playing }
                    controller.transportControls.pause()
                    controller.confirmed(track, playing = false)
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    val paused = Playback.state.value
                    assertTrue(Playback.hasResumeTarget())
                    deliver(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_UP)
                    deliver(KeyEvent.KEYCODE_MEDIA_PAUSE)
                    staysPaused(track)
                    deliver(KeyEvent.KEYCODE_HEADSETHOOK)
                    await("receiver resumes live decoder") { it.playing && it.positionMs > paused.positionMs + 250L }
                    controller.confirmed(track, playing = true)
                    // A second fallback while already playing must not toggle off.
                    deliver(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    delay(ViewConfiguration.getDoubleTapTimeout() + 200L)
                    controller.confirmed(track, playing = true)
                    val resumed = Playback.state.value
                    assertEquals(paused.playbackTurn, resumed.playbackTurn)
                    assertEquals(paused.seekRevision, resumed.seekRevision)
                    assertEquals(paused.queue, resumed.queue)
                    assertTrue(resumed.positionMs in paused.positionMs..(paused.positionMs + 6_000L))
                    assertFalse(PlaybackDisplay.visible.value)
                } finally {
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    withContext(Dispatchers.Main) {
                        try {
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            await("restore pause") { !it.playing && !it.playWhenReady && it.current == track }
                            Playback.seek(initial.positionMs)
                            await("restore position") { it.positionMs == initial.positionMs && it.queue == initial.queue }
                        } finally {
                            Playback.exitPlayback()
                            Catalog.applyPlaybackOptions()
                        }
                    }
                }
                deliver(KeyEvent.KEYCODE_MEDIA_PLAY)
                staysPaused(track)
                assertFalse(Playback.state.value.sessionActive)
            }
        }
    }

    /** Use the notification's framework transport rather than emulating relative
     * jumps with seekTo. The session must acknowledge each command exactly once.
     */
    @Test fun pausedSessionSeeksTenSecondsInBothDirections() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = withTimeout(8_000) { Playback.state.first { it.queue.size == 2 } }
                SilentPair.verify(initial)
                val track = checkNotNull(initial.current)
                try {
                    withContext(Dispatchers.Main) {
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                    }
                    await("active session") { it.current == track && it.playing && notification() != null }
                    val controller = MediaController(context, checkNotNull(token(checkNotNull(notification()))))
                    controller.confirmed(track, playing = true)
                    val controls = controller.transportControls
                    controls.pause()
                    controller.confirmed(track, playing = false)
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    val turn = Playback.state.value.playbackTurn
                    val required = SystemState.ACTION_FAST_FORWARD or SystemState.ACTION_REWIND
                    await("session offers both relative seeks") {
                        (controller.playbackState?.actions ?: 0L) and required == required
                    }

                    suspend fun jump(expected: Long, command: () -> Unit) {
                        val revision = Playback.state.value.seekRevision + 1
                        command()
                        await("paused system seek to $expected") { state ->
                            assertTrue(state.sessionActive)
                            assertFalse(state.playing || state.playWhenReady || state.interrupted)
                            assertEquals(turn, state.playbackTurn)
                            assertEquals(initial.currentIndex, state.currentIndex)
                            assertEquals(initial.queue, state.queue)
                            assertEquals(initial.upcoming, state.upcoming)
                            assertNull(state.pending)
                            assertNull(state.failed)
                            if (state.seekRevision < revision) return@await false
                            assertEquals(revision, state.seekRevision)
                            assertEquals(expected, state.positionMs)
                            controller.playbackState?.position == expected
                        }
                        controller.confirmed(track, playing = false)
                        assertFalse(PlaybackDisplay.visible.value)
                    }

                    jump(30_000L) { controls.seekTo(30_000L) }
                    jump(40_000L) { controls.fastForward() }
                    jump(30_000L) { controls.rewind() }
                    jump(5_000L) { controls.seekTo(5_000L) }
                    jump(0L) { controls.rewind() }
                    staysPaused(track)
                } finally {
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    withContext(Dispatchers.Main) {
                        try {
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            await("restore pause") { !it.playing && !it.playWhenReady && it.current == track }
                            Playback.seek(initial.positionMs)
                            await("restore position") { it.positionMs == initial.positionMs && it.queue == initial.queue }
                        } finally {
                            Playback.exitPlayback()
                            Catalog.applyPlaybackOptions()
                        }
                    }
                }
            }
        }
    }

    /** A permanent LOSS must retire the old focus request. A later explicit media
     * key may acquire a new lease without opening the app or moving the queue.
     */
    @Test fun backgroundPlayKeyReacquiresFocusAfterPermanentLoss() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = withTimeout(8_000) { Playback.state.first { it.queue.size == 2 } }
                SilentPair.verify(initial)
                val track = checkNotNull(initial.current)
                try {
                    withContext(Dispatchers.Main) {
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                    }
                    await("active session") { it.current == track && it.playing && notification() != null }
                    val controller = MediaController(context, checkNotNull(token(checkNotNull(notification()))))
                    controller.confirmed(track, playing = true)
                    val revision = Playback.state.value.seekRevision
                    controller.transportControls.seekTo(6_000L)
                    await("advancing before loss") {
                        it.playing && it.positionMs >= 6_250L && it.seekRevision == revision + 1
                    }
                    val live = Playback.state.value
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    interrupt(AudioManager.AUDIOFOCUS_GAIN) {
                        controller.confirmed(track, playing = false, interrupted = false)
                        val lost = Playback.state.value
                        assertEquals(live.playbackTurn, lost.playbackTurn)
                        assertEquals(live.seekRevision, lost.seekRevision)
                        assertTrue(lost.sessionActive && lost.positionMs >= 6_000L)
                    }
                    staysPaused(track)
                    controller.confirmed(track, playing = false)
                    val paused = Playback.state.value
                    assertEquals(live.playbackTurn, paused.playbackTurn)
                    assertEquals(live.seekRevision, paused.seekRevision)
                    assertFalse(PlaybackDisplay.visible.value)

                    // The paused decoder may settle its final output buffer. Bound the
                    // first advancing sample by real elapsed time, never a fixed wake delay.
                    val sent = SystemClock.elapsedRealtime()
                    controller.press(KeyEvent.KEYCODE_MEDIA_PLAY)
                    val resumed = withTimeout(8_000) {
                        Playback.state.first { it.playing || it.error != null || it.failed != null }
                    }
                    val elapsed = SystemClock.elapsedRealtime() - sent
                    assertTrue(resumed.playing && resumed.playWhenReady && !resumed.interrupted)
                    assertTrue(resumed.current == track && resumed.pending == null && resumed.queue == initial.queue)
                    assertEquals(paused.playbackTurn, resumed.playbackTurn)
                    assertEquals(paused.seekRevision, resumed.seekRevision)
                    assertTrue("position ${paused.positionMs} -> ${resumed.positionMs} after $elapsed ms",
                        resumed.positionMs in (paused.positionMs - 250L)..(paused.positionMs + elapsed + 250L))
                    controller.confirmed(track, playing = true)
                    await("same turn advances in background") {
                        assertTrue(it.playing && it.current == track && it.pending == null)
                        assertEquals(live.playbackTurn, it.playbackTurn)
                        assertEquals(live.seekRevision, it.seekRevision)
                        it.positionMs >= paused.positionMs + 500L
                    }
                    // A stale lease could report PLAYING but never receive a second loss.
                    interrupt {
                        controller.confirmed(track, playing = false, interrupted = true)
                    }
                    controller.confirmed(track, playing = true)
                    assertFalse(PlaybackDisplay.visible.value)
                    assertEquals(live.playbackTurn, Playback.state.value.playbackTurn)
                    assertEquals(live.seekRevision, Playback.state.value.seekRevision)
                    val observed = Playback.events.snapshot().takeLast(4)
                    assertEquals(listOf(PlaybackReason.FOCUS_LOST, PlaybackReason.USER_RESUMED,
                        PlaybackReason.FOCUS_TRANSIENT, PlaybackReason.FOCUS_RETURNED), observed.map { it.reason })
                    assertTrue(observed.all { it.background })

                    // This time the second client retains GAIN until the headset
                    // actually takes it back. A PLAYING UI alone cannot prove that.
                    // Both clients share a UID. The test client needs a visible
                    // activity to make its own initial request after a manual pause.
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    controller.transportControls.pause()
                    controller.confirmed(track, playing = false)
                    val stopped = Playback.state.value
                    val displaced = CompletableDeferred<Int>()
                    interrupt(AudioManager.AUDIOFOCUS_GAIN, onChange = { displaced.complete(it) }) {
                        scenario.moveToState(Lifecycle.State.CREATED)
                        withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                        staysPaused(track)
                        assertFalse(displaced.isCompleted)
                        controller.press(KeyEvent.KEYCODE_HEADSETHOOK)
                        assertEquals(AudioManager.AUDIOFOCUS_LOSS, withTimeout(5_000) { displaced.await() })
                        controller.confirmed(track, playing = true)
                        await("headset reclaimed focus") {
                            assertFalse(PlaybackDisplay.visible.value)
                            assertEquals(stopped.playbackTurn, it.playbackTurn)
                            assertEquals(stopped.seekRevision, it.seekRevision)
                            it.current == track && it.playing && it.positionMs >= stopped.positionMs + 500L
                        }
                    }
                } finally {
                    try {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                    } finally {
                        withContext(Dispatchers.Main) {
                            try {
                                if (Playback.state.value.current != track) Playback.playAt(initial.currentIndex)
                                if (Playback.state.value.playWhenReady) Playback.toggle()
                                await("restore paused deck") {
                                    it.current == track && !it.playWhenReady && !it.playing && it.pending == null
                                }
                                Playback.seek(initial.positionMs)
                                await("restore original position") {
                                    it.positionMs == initial.positionMs && !it.playing && it.queue == initial.queue
                                }
                            } finally {
                                Playback.exitPlayback()
                                Catalog.applyPlaybackOptions()
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun notificationTransportAndHeadsetRespectPauseAcrossFocusChanges() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = withTimeout(8_000) { Playback.state.first { it.queue.size == 2 } }
                SilentPair.verify(initial)
                val first = checkNotNull(initial.current)
                val second = initial.queue.single { it != first }
                try {
                    withContext(Dispatchers.Main) {
                        Playback.setOptions(preload = false, smooth = true)
                        Playback.playAt(initial.currentIndex)
                    }
                    await("posted media notification") { it.playing && it.current == first && notification() != null }
                    val controller = MediaController(context, checkNotNull(token(checkNotNull(notification()))))
                    assertEquals(context.packageName, controller.packageName)
                    val controls = controller.transportControls
                    controller.confirmed(first, playing = true)
                    val actions = checkNotNull(controller.playbackState).actions
                    for (action in listOf(SystemState.ACTION_SKIP_TO_NEXT, SystemState.ACTION_SKIP_TO_PREVIOUS,
                        SystemState.ACTION_PAUSE, SystemState.ACTION_PLAY, SystemState.ACTION_SEEK_TO,
                        SystemState.ACTION_STOP)) assertTrue("missing transport action $action", actions and action != 0L)

                    controller.press(KeyEvent.KEYCODE_MEDIA_NEXT)
                    controller.confirmed(second, playing = true)
                    controls.skipToPrevious()
                    controller.confirmed(first, playing = true)
                    // The platform controller can defer this key until after the new pause.
                    // A delayed toggle against the then-paused decoder would resume playback.
                    controller.press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    controls.pause()
                    controller.confirmed(first, playing = false)
                    staysPaused(first)
                    val originalFrame = Playback.state.value
                    val oldSeek = originalFrame.timelineSeek()
                    controls.skipToNext()
                    controller.confirmed(second, playing = true)
                    controls.pause()
                    controller.confirmed(second, playing = false)
                    withContext(Dispatchers.Main) {
                        val secondFrame = Playback.state.value
                        oldSeek(31_000)
                        assertEquals(secondFrame, Playback.state.value)
                    }
                    controller.press(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                    controller.confirmed(first, playing = true)
                    controls.pause()
                    controller.confirmed(first, playing = false)
                    withContext(Dispatchers.Main) {
                        val returned = Playback.state.value
                        assertEquals(originalFrame.currentIndex, returned.currentIndex)
                        assertNotEquals(originalFrame.playbackTurn, returned.playbackTurn)
                        oldSeek(31_000)
                        assertEquals(returned, Playback.state.value)
                    }
                    controller.press(KeyEvent.KEYCODE_HEADSETHOOK)
                    controller.press(KeyEvent.KEYCODE_HEADSETHOOK)
                    controller.confirmed(second, playing = false)
                    staysPaused(second)
                    controls.skipToPrevious()
                    controller.confirmed(first, playing = true)
                    controls.pause()
                    controller.confirmed(first, playing = false)
                    val beforeSeek = Playback.state.value.seekRevision
                    controls.seekTo(4_500)
                    await("paused seek") {
                        !it.playWhenReady && it.positionMs == 4_500L && it.seekRevision == beforeSeek + 1
                    }
                    withContext(Dispatchers.Main) { Playback.state.value.timelineSeek()(4_500) }
                    await("same-position app seek") {
                        !it.playWhenReady && it.positionMs == 4_500L && it.seekRevision == beforeSeek + 2
                    }
                    controller.press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    controller.confirmed(first, playing = true)

                    // A notification may reduce volume. It must not pause either a playing
                    // decoder or its successor, and giving focus back must not undo Pause.
                    interrupt(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) {
                        val before = Playback.state.value
                        val advanced = withTimeout(4_000) {
                            Playback.state.first { next ->
                                assertTrue(next.playing && next.playWhenReady && next.sessionActive)
                                assertFalse(next.interrupted)
                                assertEquals(before.playbackTurn, next.playbackTurn)
                                next.positionMs >= before.positionMs + 450L
                            }
                        }
                        assertEquals(first, advanced.current)
                        controls.skipToNext()
                        controller.confirmed(second, playing = true)
                        controls.pause()
                        controller.confirmed(second, playing = false)
                    }
                    staysPaused(second)
                    controls.skipToPrevious()
                    controller.confirmed(first, playing = true)

                    await("first advancing after notification") { it.playing && it.current == first && it.positionMs >= 300L }
                    // A confirmed replacement during the interruption must also stay silent.
                    interrupt {
                        controller.anchorInterruption(first)
                        withContext(Dispatchers.Main) {
                            val interruptedFrame = Playback.state.value
                            val interruptedAt = interruptedFrame.positionMs
                            assertEquals(4_500L, interruptedAt)
                            Playback.playAt(initial.currentIndex)
                            val reselected = Playback.state.value
                            assertNull(reselected.pending)
                            assertFalse(reselected.playing)
                            assertTrue(reselected.interrupted)
                            assertEquals(interruptedAt, reselected.positionMs)
                            assertEquals(interruptedFrame.playbackTurn, reselected.playbackTurn)
                            assertEquals(interruptedFrame.seekRevision, reselected.seekRevision)
                        }
                        controls.skipToNext()
                        controller.confirmed(second, playing = false, interrupted = true)
                    }
                    controller.confirmed(second, playing = true)
                    interrupt {
                        controller.confirmed(second, playing = false, interrupted = true)
                        await("retain foreground for focus return") { it.interrupted && foregroundPlayback() }
                        controls.pause()
                        controller.confirmed(second, playing = false)
                        await("manual pause releases foreground") { !it.interrupted && !foregroundPlayback() }
                    }
                    staysPaused(second)
                    controls.skipToPrevious()
                    controller.confirmed(first, playing = true)
                    interrupt {
                        controller.confirmed(first, playing = false, interrupted = true)
                        controller.press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                        controller.confirmed(first, playing = false)
                    }
                    staysPaused(first)
                    controls.play()
                    controller.confirmed(first, playing = true)
                    interrupt {
                        controller.anchorInterruption(first)
                        val before = Playback.state.value
                        assertEquals(4_500L, before.positionMs)
                        assertTrue(before.sessionActive && before.playWhenReady && before.interrupted)
                        cancelFromReader(scenario)
                        controller.confirmed(first, playing = false)
                        val paused = Playback.state.value
                        assertTrue(paused.sessionActive)
                        assertFalse(paused.interrupted || paused.playWhenReady || paused.playing)
                        assertEquals(before.playbackTurn, paused.playbackTurn)
                        assertEquals(before.positionMs, paused.positionMs)
                        assertEquals(before.seekRevision, paused.seekRevision)
                    }
                    staysPaused(first)
                    val prior = Playback.state.value
                    // Observe the first matching publish inline. A polling reader could silently
                    // skip a stale lyric clock issued from a synchronous position callback.
                    val observed = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            Playback.state.first { state ->
                                state.positionMs == initial.positionMs && !state.playWhenReady &&
                                    (prior.positionMs != initial.positionMs || state.seekRevision != prior.seekRevision)
                            }.seekRevision
                        }
                    }
                    controls.seekTo(initial.positionMs)
                    await("restore position") {
                        it.positionMs == initial.positionMs && !it.playWhenReady && it.seekRevision == prior.seekRevision + 1
                    }
                    assertEquals("first restored frame must acknowledge the seek", prior.seekRevision + 1, observed.await())
                    val lastSeek = Playback.state.value.seekRevision
                    val beforeExit = Playback.state.value.timelineSeek()
                    controls.stop()
                    await("released notification") { !it.sessionActive && notification() == null }
                    withContext(Dispatchers.Main) {
                        beforeExit(31_000)
                        assertFalse(Playback.waitingForService())
                    }
                    assertEquals(lastSeek, Playback.state.value.seekRevision)
                    assertEquals(initial.queue, Playback.state.value.queue)
                    staysPaused(first)
                    delay(650)
                    assertFalse(Playback.state.value.sessionActive)
                    assertNull("retired session reposted a notification", notification())
                } finally {
                    withContext(Dispatchers.Main) {
                        Playback.exitPlayback()
                        Catalog.applyPlaybackOptions()
                    }
                }
            }
        }
    }

    /** Feed the registered callback type directly. Android reserves the noisy broadcast for the system. */
    /** Deterministically reproduce a dropped final system update by restoring only
     * our previous notification, keeping the real token and the new player running.
     */
    @Test fun playingNotificationCatchesUpWithoutRestartingTheDecoder() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking {
                val initial = withTimeout(8_000) { Playback.state.first { it.queue.size == 2 } }
                SilentPair.verify(initial)
                val first = checkNotNull(initial.current)
                val second = initial.queue.single { it != first }
                try {
                    withContext(Dispatchers.Main) {
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                    }
                    await("first notification") { it.playing && it.current == first && notification() != null }
                    val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
                    val controller = MediaController(context, checkNotNull(token(checkNotNull(notification()))))
                    controller.confirmed(first, playing = true)
                    delay(1_500)
                    val previous = manager.activeNotifications.single {
                        it.packageName == context.packageName && token(it.notification) == controller.sessionToken
                    }
                    controller.transportControls.skipToNext()
                    controller.confirmed(second, playing = true)
                    val turn = Playback.state.value.playbackTurn
                    delay(250)
                    manager.notify(previous.id, previous.notification)
                    await("stale title on the live session") {
                        it.playing && it.current == second && notification()?.extras
                            ?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == first.title
                    }
                    controller.confirmed(second, playing = true)
                    assertEquals(turn, Playback.state.value.playbackTurn)
                    withContext(Dispatchers.Main) {
                        Playback.playAt(initial.currentIndex)
                        Playback.toggle()
                    }
                    controller.confirmed(first, playing = false)
                    controller.transportControls.seekTo(initial.positionMs)
                    await("restore position") { it.positionMs == initial.positionMs && !it.playing }
                } finally {
                    withContext(Dispatchers.Main) {
                        Playback.exitPlayback()
                        Catalog.applyPlaybackOptions()
                    }
                }
            }
        }
    }

    @Test fun unplugAndHeadsetToggleCancelPendingResumeAndIgnoreStaleEvents() = runBlocking {
        val intent = PlaybackIntent()
        var pauses = 0
        val receiver = HeadsetControls(intent, this,
            next = { fail("unexpected double tap") }, transport = { fail("stale headset command") }) {
            pauses++
            intent.request(false)
        }
        val noisy = Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        intent.request(true)
        receiver.onReceive(context, Intent(Intent.ACTION_HEADSET_PLUG))
        assertTrue(intent.requested)
        receiver.onReceive(context, noisy)
        assertFalse(intent.requested)
        intent.request(true)
        intent.interrupt()
        receiver.onReceive(context, noisy)
        assertFalse(intent.regain())
        intent.request(true)
        val hook = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK)
        assertFalse(receiver.handleToggle(hook, legacy = false))
        assertTrue(receiver.handleToggle(hook))
        intent.interrupt()
        assertFalse(receiver.handleToggle(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
        assertTrue(receiver.handleToggle(hook))
        assertTrue(receiver.handleToggle(KeyEvent.changeTimeRepeat(hook, 10, 1)))
        assertFalse(intent.regain())
        // The pending press would resume a paused decoder. An unplug must veto that
        // even though it does not change the already-false requested state.
        assertTrue(receiver.handleToggle(hook))
        receiver.onReceive(context, noisy)
        delay(ViewConfiguration.getDoubleTapTimeout() + 100L)
        assertFalse(intent.requested)
        assertTrue(receiver.handleToggle(hook))
        receiver.close()
        intent.request(true)
        intent.interrupt()
        receiver.onReceive(context, noisy)
        receiver.handleToggle(hook)
        assertTrue(intent.regain())
        assertEquals(4, pauses)
    }
}
