package cn.flc.bk.player

import android.app.Application
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the command handed to Quick Settings without changing the emulator's
 * tile layout. Only the app's own session and verified silent pair are involved.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackTileDeviceTest {
    private suspend fun await(label: String, condition: (PlaybackState) -> Boolean) =
        withTimeoutOrNull(8_000) { Playback.state.first(condition) } ?: run {
            val s = Playback.state.value
            error("$label index=${s.currentIndex} position=${s.positionMs} playing=${s.playing} " +
                "requested=${s.playWhenReady} interrupted=${s.interrupted} session=${s.sessionActive}")
        }

    private fun owner(): PlaybackService? {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService?)?.also { check(Playback.isCurrent(it)) }
    }

    private fun sameQueue(a: PlaybackState, b: PlaybackState) =
        a.queue == b.queue && a.currentIndex == b.currentIndex && a.upcoming == b.upcoming &&
            a.mode == b.mode && a.queueRevision == b.queueRevision

    /** Anchor the paused decoder after any last audio buffer has settled. */
    private suspend fun checkpoint(ms: Long): PlaybackState {
        val paused = await("pause") {
            !it.playing && !it.playWhenReady && !it.interrupted && it.pending == null && it.sessionActive
        }
        Playback.seek(ms)
        return await("paused checkpoint") {
            it.positionMs == ms && it.seekRevision == paused.seekRevision + 1 && !it.playing && !it.playWhenReady
        }.also { assertTrue(sameQueue(paused, it) && it.playbackTurn == paused.playbackTurn) }
    }

    private suspend fun staysPaused(paused: PlaybackState) {
        assertFalse(Playback.waitingForService())
        assertNull("A stale command or focus return changed the paused row", withTimeoutOrNull(800) {
            Playback.state.first {
                it.playing || it.playWhenReady || it.interrupted || it.pending != null || it.failed != null ||
                    it.positionMs != paused.positionMs || it.playbackTurn != paused.playbackTurn ||
                    it.seekRevision != paused.seekRevision || it.sessionActive != paused.sessionActive ||
                    !sameQueue(it, paused)
            }
        })
        assertFalse(Playback.waitingForService())
    }

    private suspend fun resume(app: Application, paused: PlaybackState) {
        val service = owner()
        val play = checkNotNull(Playback.tileCommand())
        staysPaused(paused)
        assertSame("Reading the tile started a session", service, owner())
        val start = SystemClock.elapsedRealtime()
        assertTrue(Playback.executeTile(app, play))
        val resumed = await("tile resume") { it.playing || it.failed != null }
        val elapsed = SystemClock.elapsedRealtime() - start
        assertTrue(resumed.playing && resumed.playWhenReady && !resumed.interrupted && resumed.sessionActive)
        assertTrue(sameQueue(resumed, paused) && resumed.pending == null && resumed.failed == null)
        assertEquals(paused.playbackTurn, resumed.playbackTurn)
        assertEquals(paused.seekRevision, resumed.seekRevision)
        assertTrue(resumed.positionMs in (paused.positionMs - 200L)..(paused.positionMs + elapsed + 500L))
        if (service != null) assertSame(service, owner())
        assertFalse("The old play command paused the new playback", Playback.executeTile(app, play))
        val advanced = await("tile decoder advances") { !it.playing || it.positionMs >= resumed.positionMs + 350L }
        assertTrue(advanced.playing && advanced.playWhenReady && sameQueue(advanced, paused))
        assertEquals(paused.playbackTurn, advanced.playbackTurn)
        assertFalse(PlaybackDisplay.visible.value)
    }

    @Test fun tileCommandsPauseResumeAndRejectStaleActionsAcrossServiceRelease() = fixture { app, initial ->
        val live = checkNotNull(owner())
        val pause = checkNotNull(Playback.tileCommand())
        assertTrue(Playback.executeTile(app, pause))
        val paused = checkpoint(8_000L)
        assertTrue(sameQueue(initial, paused))
        assertEquals(initial.playbackTurn, paused.playbackTurn)
        assertSame(live, owner())
        assertFalse("A second pause became play", Playback.executeTile(app, pause))
        resume(app, paused)

        // A newer in-app pause wins over a tile rendered while playing.
        val oldPause = checkNotNull(Playback.tileCommand())
        Playback.toggle()
        val second = checkpoint(12_000L)
        assertFalse(Playback.executeTile(app, oldPause))
        val oldPlay = checkNotNull(Playback.tileCommand())
        live.onTaskRemoved(Intent(app, MainActivity::class.java))
        val detached = Playback.state.value
        assertNull(owner())
        assertFalse(detached.playing || detached.playWhenReady || detached.sessionActive)
        assertTrue(sameQueue(detached, second) && Playback.hasResumeTarget())
        assertEquals(second.positionMs, detached.positionMs)
        assertNotEquals(second.playbackTurn, detached.playbackTurn)
        assertFalse("Retired turn resumed the row", Playback.executeTile(app, oldPlay))
        resume(app, detached)

        Playback.toggle()
        val last = checkpoint(15_000L)
        val retired = checkNotNull(Playback.tileCommand())
        Playback.exitPlayback()
        val exited = Playback.state.value
        assertTrue(sameQueue(last, exited) && !exited.sessionActive)
        assertEquals(last.positionMs, exited.positionMs)
        assertNull(Playback.tileCommand())
        assertFalse(Playback.executeTile(app, retired))
        staysPaused(exited)
        assertNull(owner())
    }

    /** Hold focus with a second client that never starts audio or changes volume. */
    private suspend fun interrupt(app: Application, gain: Int, block: suspend () -> PlaybackState): PlaybackState {
        val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
        val request = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { }
            .build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(request))
            return block()
        } finally {
            audio.abandonAudioFocusRequest(request)
        }
    }

    @Test fun tileCancelsTransientResumeAndReacquiresAfterPermanentLoss() = fixture { app, initial ->
        val live = checkNotNull(owner())
        val paused = interrupt(app, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE) {
            val interrupted = await("temporary interruption") { it.interrupted && !it.playing }
            assertTrue(interrupted.playWhenReady && sameQueue(initial, interrupted))
            val cancel = checkNotNull(Playback.tileCommand())
            assertTrue(Playback.executeTile(app, cancel))
            val stopped = checkpoint(9_000L)
            assertFalse(Playback.executeTile(app, cancel))
            stopped
        }
        resume(app, paused)
        val lost = interrupt(app, AudioManager.AUDIOFOCUS_GAIN) { checkpoint(14_000L) }
        assertEquals(initial.playbackTurn, lost.playbackTurn)
        assertTrue(sameQueue(initial, lost))
        resume(app, lost)
        assertSame(live, owner())
    }

    /** Run the production commands on Main. Task removal releases the real decoder,
     * while the test process remains available to restore the original paused queue.
     */
    private fun fixture(test: suspend (Application, PlaybackState) -> Unit) {
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(network.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                check(Catalog.prefs.queueRestore() == QueueRestore.FULL)
                val song = checkNotNull(initial.current)
                val other = initial.queue.single { it != song }
                try {
                    Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                    Playback.playAll(initial.queue, initial.currentIndex)
                    await("play") { it.current == song && it.playing && it.pending == null }
                    Playback.enqueueNext(other)
                    val playing = await("heard with insertion") {
                        it.playing && it.positionMs >= 350L && it.current == song && it.upcoming == listOf(other)
                    }
                    withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    test(app, playing)
                    assertNull(network.activeNetwork)
                } finally {
                    withContext(NonCancellable) {
                        try {
                            withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore queue") {
                                    it.current == song && it.playing && it.queue == initial.queue &&
                                        it.upcoming.isEmpty() && it.pending == null
                                }
                                Playback.toggle()
                                await("restore pause") { !it.playing && !it.playWhenReady }
                                Playback.seek(initial.positionMs)
                                await("restore position") { it.positionMs == initial.positionMs }
                                delay(350)
                            }
                        } finally {
                            if (session.isCurrentSession()) Playback.exitPlayback()
                            Catalog.applyPlaybackOptions()
                        }
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.upcoming, restored.upcoming)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
            }
        }
    }
}
