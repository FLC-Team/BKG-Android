package cn.flc.bk.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.MainActivity
import cn.flc.bk.sameSongQueue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real service commands, only on the disposable two-file offline guest. No library edits. */
@RunWith(AndroidJUnit4::class)
class LibraryQueuePlaybackDeviceTest {
    private suspend fun await(label: String, ready: (PlaybackState) -> Boolean) =
        withTimeoutOrNull(8_000) { Playback.state.first(ready) } ?: error("Timed out waiting for $label")

    @Test fun coldCancellationAndRemovalKeepTheOldTimelineUntilReplacementIsReady() {
        val runner = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("queueEditFixture") == "silent-pair")
        SilentPair.requireEmulator()
        val app = runner.targetContext
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("silent pair") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val first = initial.queue[0]
                val last = initial.queue[1]
                val other = initial.queue[1 - initial.currentIndex]
                val states = mutableListOf<PlaybackState>()
                val watcher = launch(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    Playback.state.collect { states += it }
                }
                try {
                    Playback.enqueueNext(other)
                    val openMenu = await("priority") { it.upcoming == listOf(other) }
                    // The queue-only service releases itself after 750 ms. It never decoded a song.
                    delay(1200)
                    val cold = Playback.state.value
                    assertFalse(cold.sessionActive)
                    assertTrue("idle teardown invalidated an unchanged queue", openMenu.sameSongQueue(cold))
                    Playback.remove(1, initial)
                    assertFalse(Playback.waitingForService())
                    Playback.cancelNext(openMenu.upcoming.single(), openMenu)
                    // An old remove action cannot be queued behind that cold cancellation.
                    Playback.remove(1, cold)
                    val cancelled = await("cold cancellation") { it.upcoming.isEmpty() }
                    assertEquals(initial.queue, cancelled.queue)
                    assertEquals(initial.positionMs, cancelled.positionMs)
                    assertFalse(cancelled.playWhenReady || cancelled.playing)

                    // The UI may never observe the brief gap between two identical priority turns.
                    Playback.enqueueNext(other)
                    val former = Playback.state.value
                    Playback.cancelNext(other)
                    Playback.enqueueNext(other)
                    val newer = Playback.state.value
                    assertEquals(former.upcoming, newer.upcoming)
                    Playback.cancelNext(former.upcoming.single(), former)
                    assertEquals("a stale cancellation consumed a new priority", listOf(other), Playback.state.value.upcoming)
                    Playback.cancelNext(newer.upcoming.single(), newer)
                    assertTrue(Playback.state.value.upcoming.isEmpty())

                    // Deleting the paused final occurrence requests playback of row zero.
                    Playback.next()
                    val prepared = await("first switch") { it.current == other && it.pending == null }
                    if (prepared.current != last) Playback.next()
                    await("last confirmed") { it.current == last && it.pending == null && it.playing }
                    Playback.toggle()
                    await("pause before deletion") { !it.playing && !it.playWhenReady }
                    Playback.seek(8_000)
                    val old = await("paused seek") { it.positionMs == 8_000L }
                    states.clear()
                    Playback.remove(1, old)
                    val started = Playback.state.value
                    assertEquals(first, started.pending)
                    assertEquals(PlaybackLoadStage.RESOLVING, started.loadStage)
                    Playback.remove(0, old)
                    val confirmed = await("replacement") { it.pending == null && it.current == first && it.playing }
                    assertEquals(listOf(first), confirmed.queue)
                    assertNull(confirmed.loadStage)
                    assertNotEquals(old.playbackTurn, confirmed.playbackTurn)
                    val waiting = states.filter { it.pending != null }
                    assertEquals(listOf(PlaybackLoadStage.RESOLVING, PlaybackLoadStage.BUFFERING),
                        waiting.map { it.loadStage }.distinct())
                    for (sample in waiting) {
                        assertEquals(old.current, sample.current)
                        assertEquals(old.queue, sample.queue)
                        assertEquals(old.playbackTurn, sample.playbackTurn)
                        assertEquals(old.positionMs, sample.positionMs)
                        assertEquals(first, sample.pending)
                        assertFalse(sample.playing)
                        assertTrue(sample.playWhenReady)
                    }
                    assertTrue(confirmed.playWhenReady)
                    Playback.toggle()
                    await("pause after replacement") { !it.playing && !it.playWhenReady }
                    verifyBoundReopen(app, last, confirmed)
                    Log.i("BKQueueEdit", "coldCancel=true boundReopen=true phases=${waiting.map { it.loadStage }.distinct()} paused=true")
                } finally {
                    withContext(NonCancellable) {
                        watcher.cancelAndJoin()
                        try {
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            val state = await("settled") { !it.playing && !it.playWhenReady && it.pending == null }
                            if (state.queue == listOf(first)) {
                                Playback.enqueueNext(last)
                                await("restore second row") { it.queue == initial.queue }
                            }
                            Playback.state.value.upcoming.forEach { Playback.cancelNext(it) }
                            if (Playback.state.value.current != initial.current) {
                                Playback.next()
                                Playback.toggle()
                            }
                            await("restore selection") {
                                it.queue == initial.queue && it.currentIndex == initial.currentIndex &&
                                    it.pending == null && it.upcoming.isEmpty() && !it.playWhenReady
                            }
                            Playback.seek(initial.positionMs)
                            await("restore position") { it.positionMs == initial.positionMs }
                        } finally {
                            Playback.exitPlayback()
                            delay(400)
                        }
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertEquals(initial.upcoming, restored.upcoming)
                assertNull(restored.loadStage)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
            }
        }
    }

    /** Only on a verified disposable queue. Check the first command and a later veto while
     * the first row is preparing. A second enqueue must preserve that veto and FIFO order.
     */
    @Test fun emptyQueuePlaysTheFirstInsertionAndHonorsANewerPause() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("queueEditFixture") == "silent-pair")
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("silent pair") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val first = initial.queue.first()
                val last = initial.queue.last()
                try {
                    Playback.clear()
                    await("empty") { it.queue.isEmpty() && it.pending == null }
                    Playback.enqueueNext(initial.queue)
                    val batch = await("play first insertion") { it.current == first && it.playing && it.playWhenReady }
                    assertEquals(initial.queue, batch.queue)
                    assertEquals(listOf(last), batch.upcoming)

                    Playback.clear()
                    Playback.enqueueNext(first)
                    assertEquals(first, Playback.state.value.pending)
                    assertTrue(Playback.state.value.playWhenReady)
                    Playback.toggle()
                    Playback.enqueueNext(last)
                    val paused = await("pause before confirmation") { it.current == first && it.pending == null }
                    assertEquals(initial.queue, paused.queue)
                    assertEquals(listOf(last), paused.upcoming)
                    assertFalse(paused.playWhenReady || paused.playing)
                } finally {
                    try {
                        Playback.playAll(initial.queue, initial.currentIndex)
                        Playback.toggle()
                        await("restore selection") {
                            it.current == initial.current && it.queue == initial.queue && it.pending == null &&
                                it.upcoming.isEmpty() && !it.playWhenReady && !it.playing
                        }
                        Playback.seek(initial.positionMs)
                        await("restore position") { it.positionMs == initial.positionMs }
                    } finally {
                        Playback.exitPlayback()
                        delay(400)
                    }
                }
            }
        }
    }

    /** A controller binding can keep the same Service object alive across stopSelf(). */
    private suspend fun verifyBoundReopen(app: Context, last: Track, confirmed: PlaybackState) {
        val connected = CompletableDeferred<Unit>()
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { connected.complete(Unit) }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(app, PlaybackService::class.java).setAction("androidx.media3.session.MediaSessionService")
        check(app.bindService(intent, binding, Context.BIND_AUTO_CREATE))
        try {
            withTimeout(5_000) { connected.await() }
            Playback.exitPlayback()
            val retired = Playback.state.value
            assertNotEquals(confirmed.playbackTurn, retired.playbackTurn)
            Playback.enqueueNext(last)
            val reopened = await("bound edit") { it.upcoming == listOf(last) }
            delay(1_200)
            val idle = Playback.state.value
            assertTrue("bound teardown invalidated a fresh menu", reopened.sameSongQueue(idle))
            assertFalse(idle.playing || idle.playWhenReady || idle.sessionActive)
            Playback.cancelNext(reopened.upcoming.single(), reopened)
            await("bound cancellation") { it.upcoming.isEmpty() }
        } finally {
            app.unbindService(binding)
        }
    }
}
