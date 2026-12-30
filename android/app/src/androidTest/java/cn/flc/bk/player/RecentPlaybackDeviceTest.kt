package cn.flc.bk.player

import android.app.Application
import android.content.ComponentName
import android.content.Intent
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

/** A system client may browse several times before the user presses Play. Exercise
 * the real paused service and its task-removal callback without killing the test runner.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class RecentPlaybackDeviceTest {
    @Suppress("DEPRECATION")
    @Test fun systemBrowserIsPermissionGatedAndThePlayerRemainsPrivate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        val browser = pm.getServiceInfo(ComponentName(context, RecentPlaybackService::class.java), 0)
        assertTrue(browser.exported)
        assertEquals(android.Manifest.permission.MEDIA_CONTENT_CONTROL, browser.permission)
        assertFalse(pm.getServiceInfo(ComponentName(context, PlaybackService::class.java), 0).exported)
        assertFalse(pm.getReceiverInfo(ComponentName(context, ResumeButtonReceiver::class.java), 0).exported)
        assertFalse(context.isRecentSystemUi(context.packageName, android.os.Process.myUid()))
        assertFalse(context.isRecentSystemUi("com.android.systemui", android.os.Process.myUid()))
        assertFalse(context.isRecentSystemUi("com.android.systemui", -1))
    }

    private suspend fun await(label: String, predicate: (PlaybackState) -> Boolean) =
        withTimeoutOrNull(8_000) { Playback.state.first(predicate) } ?: run {
            val s = Playback.state.value
            error("$label index=${s.currentIndex} position=${s.positionMs} stage=${s.loadStage} " +
                "playing=${s.playing} requested=${s.playWhenReady} session=${s.sessionActive} failed=${s.failed != null}")
        }

    private fun owner(): PlaybackService? {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService?)?.also { check(Playback.isCurrent(it)) }
    }

    /** Anchor on a paused seek, after the first samples have earned a resume target. */
    private suspend fun pauseAt(song: Track, ms: Long): PlaybackState {
        await("advancing") { it.current == song && it.pending == null && it.playing && it.positionMs >= 350L }
        Playback.toggle()
        await("paused") { !it.playing && !it.playWhenReady && it.current == song && it.sessionActive }
        Playback.seek(ms)
        return await("paused checkpoint") {
            it.current == song && it.positionMs == ms && !it.playing && !it.playWhenReady && it.pending == null
        }
    }

    /** The exposed row must remain inert even if the system polls again after release. */
    private suspend fun readPaused(state: PlaybackState): RecentPlayback {
        val service = owner()
        assertEquals(state.sessionActive, service != null)
        val row = checkNotNull(Playback.recentPlayback())
        assertEquals(state.playbackTurn, row.turn)
        assertEquals(state.currentIndex, row.index)
        assertEquals(checkNotNull(state.current).title, row.title)
        assertFalse(row.subtitle.contains("://") || row.subtitle.contains("local:"))
        assertEquals(row, Playback.recentPlayback())
        stillPaused(state)
        assertSame(service, owner())
        return row
    }

    private suspend fun stillPaused(state: PlaybackState) {
        assertFalse(Playback.waitingForService())
        assertNull(withTimeoutOrNull(450) {
            Playback.state.first {
                it.playing || it.playWhenReady || it.pending != null || it.failed != null ||
                    it.playbackTurn != state.playbackTurn || it.currentIndex != state.currentIndex ||
                    it.positionMs != state.positionMs || it.sessionActive != state.sessionActive ||
                    it.queue != state.queue || it.upcoming != state.upcoming
            }
        })
        assertFalse(Playback.waitingForService())
    }

    private suspend fun resume(app: Application, row: RecentPlayback, paused: PlaybackState): PlaybackState {
        val start = SystemClock.elapsedRealtime()
        assertTrue(Playback.resumeRecent(app, row))
        val resumed = await("explicit resume") { it.playing || it.failed != null }
        assertTrue(resumed.playing && resumed.playWhenReady && resumed.sessionActive)
        assertNull(resumed.pending)
        assertNull(resumed.failed)
        assertEquals(paused.queue, resumed.queue)
        assertEquals(paused.currentIndex, resumed.currentIndex)
        assertEquals(paused.upcoming, resumed.upcoming)
        val elapsed = SystemClock.elapsedRealtime() - start
        assertTrue(resumed.positionMs in (paused.positionMs - 200)..(paused.positionMs + elapsed + 500))
        await("resumed decoder advances") {
            it.current == paused.current && it.playbackTurn == resumed.playbackTurn &&
                it.playing && it.positionMs >= resumed.positionMs + 350L
        }
        assertFalse(PlaybackDisplay.visible.value)
        return resumed
    }

    @Test fun recentQueriesStaySilentAndOnlyTheLatestPausedRowResumesInBackground() {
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
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                try {
                    Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                    Playback.playAll(initial.queue, initial.currentIndex)
                    await("local playback") { it.current == original && it.playing }
                    Playback.enqueueNext(other)
                    val first = pauseAt(original, 5_000L)
                    assertEquals(listOf(other), first.upcoming)
                    withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                    withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                    val live = checkNotNull(owner())
                    val liveRow = readPaused(first)
                    val continued = resume(app, liveRow, first)
                    assertSame(live, owner())
                    assertEquals(first.playbackTurn, continued.playbackTurn)
                    assertEquals(first.seekRevision, continued.seekRevision)

                    val paused = pauseAt(original, 12_000L)
                    live.onTaskRemoved(Intent(app, MainActivity::class.java))
                    val detached = Playback.state.value
                    assertNull(owner())
                    assertFalse(detached.sessionActive || detached.playing || detached.playWhenReady)
                    assertNotEquals(paused.playbackTurn, detached.playbackTurn)
                    assertEquals(paused.current, detached.current)
                    assertEquals(paused.queue, detached.queue)
                    assertEquals(paused.upcoming, detached.upcoming)
                    assertEquals(paused.positionMs, detached.positionMs)
                    assertFalse(Playback.resumeRecent(app, liveRow))
                    val fresh = readPaused(detached)
                    resume(app, fresh, detached)
                    checkNotNull(owner())

                    val beforeSwitch = readPaused(pauseAt(original, 16_000L))
                    // All three calls run in one main-loop turn before the next WAV can prepare.
                    Playback.playAt(initial.queue.indexOf(other))
                    assertEquals(other, Playback.state.value.pending)
                    assertNull(Playback.recentPlayback())
                    assertFalse(Playback.resumeRecent(app, beforeSwitch))
                    assertEquals(other, Playback.state.value.pending)
                    val second = pauseAt(other, 4_000L)
                    assertTrue(second.upcoming.isEmpty())
                    assertFalse(Playback.resumeRecent(app, beforeSwitch))
                    val latest = readPaused(second)
                    Playback.exitPlayback()
                    val stopped = Playback.state.value
                    assertNull(Playback.recentPlayback())
                    assertFalse(Playback.resumeRecent(app, latest))
                    stillPaused(stopped)
                    assertNull(owner())
                    assertFalse(PlaybackDisplay.visible.value)
                    assertNull(network.activeNetwork)
                } finally {
                    withContext(NonCancellable) {
                        try {
                            withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore queue") {
                                    it.current == original && it.playing && it.queue == initial.queue &&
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
                            delay(400)
                        }
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.upcoming, restored.upcoming)
                assertEquals(initial.positionMs, restored.positionMs)
                assertFalse(restored.sessionActive || restored.playing || restored.playWhenReady)
            }
        }
    }
}
