package cn.flc.bk.player

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Count the app's actual committed progress notifications, not frames or simulated battery use.
 * TrafficStats includes all activity for this UID. Never report a track, account or URL.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackCadenceDeviceTest {
    private suspend fun await(condition: (PlaybackState) -> Boolean) =
        withTimeout(8_000) { Playback.state.first(condition) }

    /** The current deck must reach ENDED before the service can open the next local
     * document. No preloaded timeline, foreground ticker or overlap can mask that gap.
     */
    @Test fun naturalBackgroundHandoffWithoutPreloadingKeepsTheQueueAndIntent() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                try {
                    withContext(Dispatchers.Main) {
                        Playback.setOptions(preload = false, smooth = false)
                        Playback.playAt(initial.currentIndex)
                    }
                    val first = await { it.playing && it.current == original && it.pending == null }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(2_000) { PlaybackDisplay.visible.first { !it } }
                    withContext(Dispatchers.Main) { Playback.seek(89_000L) }
                    val continued = await {
                        check(it.playWhenReady && !it.interrupted && it.failed == null)
                        it.current == other && it.playing && it.pending == null && it.positionMs > 0L
                    }
                    assertTrue(continued.sessionActive)
                    assertEquals(TrackChange.AUTO, continued.change)
                    assertNotEquals(first.playbackTurn, continued.playbackTurn)
                    assertEquals(initial.queue, continued.queue)
                    withContext(Dispatchers.Main) {
                        Playback.toggle()
                        await { !it.playing && !it.playWhenReady }
                        Playback.previous()
                        Playback.toggle()
                        await { it.current == original && it.pending == null && !it.playWhenReady }
                        Playback.seek(initial.positionMs)
                        await { it.positionMs == initial.positionMs && !it.playing }
                    }
                    // Reattach the activity before stopping the service so the instrumentation
                    // host does not have to close an activity behind the empty test task.
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    assertFalse(Playback.state.value.playWhenReady)
                    assertEquals(initial.positionMs, Playback.state.value.positionMs)
                } finally {
                    withContext(Dispatchers.Main) {
                        Playback.exitPlayback()
                        Catalog.applyPlaybackOptions()
                    }
                }
            }
        }
    }

    private suspend fun sample(tag: String, original: Track): Int {
        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        val start = Playback.state.value.positionMs
        val time = SystemClock.elapsedRealtime()
        var updates = 0
        withTimeoutOrNull(3_400) {
            Playback.state.map { state ->
                check(state.current == original && state.playing && state.pending == null)
                state.positionMs
            }.distinctUntilChanged().drop(1).collect { updates++ }
        }
        val advanced = Playback.state.value.positionMs - start
        fun delta(end: Long, begin: Long): Long = if (begin < 0 || end < begin) -1 else end - begin
        Log.i("BKCadence", "$tag elapsedMs=${SystemClock.elapsedRealtime() - time} " +
            "updates=$updates advancedMs=$advanced rx=${delta(TrafficStats.getUidRxBytes(uid), rx)} " +
            "tx=${delta(TrafficStats.getUidTxBytes(uid), tx)}")
        assertTrue("$tag did not advance", advanced >= 2_000)
        return updates
    }

    @Test fun hiddenPlayerSlowsUpdatesWithoutDelayingTransportOrHandoff() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                try {
                    withContext(Dispatchers.Main) {
                        Playback.setOptions(preload = true, smooth = true, gapless = false)
                        val start = SystemClock.elapsedRealtime()
                        Playback.playAt(initial.currentIndex)
                        val confirmed = await { it.playing && it.current == original && it.pending == null }
                        val playing = SystemClock.elapsedRealtime()
                        // An upgraded fixture can be paused in the middle of the file. Its
                        // restored position alone is not evidence of a new playback update.
                        await { it.playing && it.current == original && it.positionMs > confirmed.positionMs }
                        val progress = SystemClock.elapsedRealtime()
                        Playback.next()
                        await { it.playing && it.current == other && it.pending == null }
                        val next = SystemClock.elapsedRealtime()
                        Playback.previous()
                        await { it.playing && it.current == original && it.pending == null }
                        Log.i("BKCadence", "playingMs=${playing - start} progressMs=${progress - start} " +
                            "nextMs=${next - progress} previousMs=${SystemClock.elapsedRealtime() - next}")
                    }
                    delay(600)
                    val shown = sample("visible", original)
                    scenario.moveToState(Lifecycle.State.CREATED)
                    delay(500)
                    val hidden = sample("background", original)
                    assertFalse(PlaybackDisplay.visible.value)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    withTimeout(2_000) { PlaybackDisplay.visible.first { it } }
                    val resumed = Playback.state.value.positionMs
                    await { it.playing && it.current == original && it.positionMs > resumed }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    withTimeout(2_000) { PlaybackDisplay.visible.first { !it } }
                    withContext(Dispatchers.Main) {
                        Playback.seek(87_200)
                        val tail = await { it.playing && it.current == original && it.positionMs >= 87_200 }
                        val before = SystemClock.elapsedRealtime()
                        var lastPosition = tail.positionMs
                        val switched = await {
                            if (it.current == original) lastPosition = it.positionMs
                            it.playing && it.current == other && it.pending == null
                        }
                        Log.i("BKCadence", "tailRemainingMs=${tail.durationMs - tail.positionMs} " +
                            "elapsedToAutoMs=${SystemClock.elapsedRealtime() - before} " +
                            "lastOriginalRemainingMs=${tail.durationMs - lastPosition}")
                        assertEquals(TrackChange.AUTO, switched.change)
                        assertNull(switched.failed)
                        Playback.toggle()
                        await { !it.playWhenReady && !it.playing }
                    }
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    withContext(Dispatchers.Main) {
                        assertFalse(Playback.state.value.playWhenReady)
                        Playback.previous()
                        Playback.toggle()
                        await { !it.playWhenReady && !it.playing && it.current == original && it.pending == null }
                        Playback.seek(initial.positionMs)
                        await { it.positionMs == initial.positionMs }
                    }
                    assertEquals(initial.queue, Playback.state.value.queue)
                    assertTrue("visible progress updates: $shown", shown >= 12)
                    assertTrue("hidden progress updates: $hidden", hidden in 2..5)
                } finally {
                    withContext(Dispatchers.Main) {
                        Playback.exitPlayback()
                        Catalog.applyPlaybackOptions()
                        delay(400)
                    }
                }
            }
        }
    }
}
