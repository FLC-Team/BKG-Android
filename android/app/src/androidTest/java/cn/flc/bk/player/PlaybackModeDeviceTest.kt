package cn.flc.bk.player

import android.net.ConnectivityManager
import android.provider.Settings
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only the offline, disposable silent-pair fixture. No settings, imports or account changes. */
@RunWith(AndroidJUnit4::class)
class PlaybackModeDeviceTest {
    private suspend fun await(label: String, condition: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(8_000) { Playback.state.first(condition) } ?: run {
            val state = Playback.state.value
            error("$label: mode=${state.mode}, index=${state.currentIndex}, playing=${state.playing}, " +
                "pending=${state.pending != null}, priority=${state.upcoming.size}, failed=${state.failed != null}")
        }

    @Test fun directChoiceSurvivesStartupPendingNavigationAndPausedRestore() {
        SilentPair.requireEmulator()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(context.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                try {
                    Playback.exitPlayback()
                    val cold = Playback.state.value
                    Playback.selectMode(PlayMode.LOOP)
                    assertFalse(Playback.waitingForService())
                    assertSame(cold, Playback.state.value)

                    // Flush all five commands in order. LOOP looks redundant on screen,
                    // but must win over SHUFFLE before the legacy cycle command runs.
                    Playback.selectMode(PlayMode.SHUFFLE)
                    Playback.selectMode(PlayMode.LOOP)
                    Playback.cycleMode()
                    Playback.next()
                    Playback.toggle()
                    val paused = await("start and advance") {
                        it.current == other && it.pending == null && it.sessionActive
                    }
                    assertEquals(PlayMode.SINGLE, paused.mode)
                    assertFalse(paused.playing || paused.playWhenReady)
                    Playback.seek(12_000L)
                    Playback.enqueueNext(original)
                    Playback.selectMode(PlayMode.SHUFFLE)
                    val shuffled = Playback.state.value
                    assertEquals(PlayMode.SHUFFLE, shuffled.mode)
                    assertEquals(paused.playbackTurn, shuffled.playbackTurn)
                    assertEquals(12_000L, shuffled.positionMs)
                    assertEquals(listOf(original), shuffled.upcoming)
                    assertFalse(shuffled.playing || shuffled.playWhenReady)
                    Playback.selectMode(PlayMode.SHUFFLE)
                    assertSame(shuffled, Playback.state.value)

                    // The decoder cannot confirm mid-turn. The FIFO belongs to the live
                    // queue until that exact candidate commits under the final mode.
                    Playback.next()
                    assertTrue(Playback.state.value.playWhenReady)
                    Playback.toggle()
                    for (mode in listOf(PlayMode.SINGLE, PlayMode.SHUFFLE, PlayMode.SHUFFLE)) {
                        Playback.selectMode(mode)
                        val pending = Playback.state.value
                        assertEquals(mode, pending.mode)
                        assertEquals(other, pending.current)
                        assertEquals(original, pending.pending)
                        assertEquals(listOf(original), pending.upcoming)
                        assertEquals(paused.playbackTurn, pending.playbackTurn)
                        assertFalse(pending.playing || pending.playWhenReady)
                    }
                    val confirmed = await("priority row") { it.current == original && it.pending == null }
                    assertEquals(PlayMode.SHUFFLE, confirmed.mode)
                    assertNotEquals(paused.playbackTurn, confirmed.playbackTurn)
                    assertTrue(confirmed.upcoming.isEmpty())
                    assertFalse(confirmed.playing || confirmed.playWhenReady)

                    Playback.seek(14_000L)
                    Playback.enqueueNext(other)
                    Playback.exitPlayback()
                    val detached = Playback.state.value
                    assertEquals(PlayMode.SHUFFLE, detached.mode)
                    assertEquals(14_000L, detached.positionMs)
                    assertEquals(listOf(other), detached.upcoming)
                    assertFalse(detached.sessionActive || detached.playWhenReady || detached.playing)
                    Playback.selectMode(PlayMode.SHUFFLE)
                    assertFalse(Playback.waitingForService())
                    assertSame(detached, Playback.state.value)

                    Playback.toggle()
                    val playing = await("resume silence") { it.playing && it.playWhenReady && it.pending == null }
                    assertEquals(PlayMode.SHUFFLE, playing.mode)
                    assertEquals(original, playing.current)
                    assertTrue(playing.positionMs >= 14_000L)
                    for (mode in listOf(PlayMode.SINGLE, PlayMode.LOOP)) {
                        Playback.selectMode(mode)
                        val now = Playback.state.value
                        assertEquals(mode, now.mode)
                        assertEquals(playing.playbackTurn, now.playbackTurn)
                        assertEquals(playing.seekRevision, now.seekRevision)
                        assertEquals(listOf(other), now.upcoming)
                        assertNull(now.pending)
                        assertTrue(now.playing && now.playWhenReady)
                    }
                } finally {
                    try {
                        if (Playback.state.value.playWhenReady) Playback.toggle()
                        await("settle") { !it.playing && !it.playWhenReady && it.pending == null }
                        Playback.selectMode(initial.mode)
                        Playback.state.value.upcoming.forEach { Playback.cancelNext(it) }
                        if (Playback.state.value.current != original) {
                            Playback.next()
                            Playback.toggle()
                        }
                        await("restore order") {
                            it.mode == initial.mode && it.current == original && it.pending == null &&
                                it.upcoming.isEmpty() && !it.playing && !it.playWhenReady
                        }
                        Playback.seek(initial.positionMs)
                        await("restore position") { it.positionMs == initial.positionMs }
                    } finally {
                        Playback.exitPlayback()
                        delay(400)
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertEquals(initial.mode, restored.mode)
                assertEquals(initial.upcoming, restored.upcoming)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
            }
        }
    }
}
