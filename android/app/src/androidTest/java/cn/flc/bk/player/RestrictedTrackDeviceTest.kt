package cn.flc.bk.player

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import cn.flc.bk.toPlaybackSource
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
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
import uniffi.bk_core.ApiException
import uniffi.bk_core.Playback as ApiPlayback

/** Real Media3 handoff with a synthetic catalogue grant and two verified local WAVs.
 * The resolver never contacts the service, even when the internal route appears usable.
 */
@RunWith(AndroidJUnit4::class)
class RestrictedTrackDeviceTest {
    private enum class Case {
        AUTO_RESTRICTED, DIRECT_RESTRICTED, AUTO_DENIED, FOCUS_RETURN, FOCUS_PAUSE,
        REPLAY_BEFORE_C, REPLAY_ONLY
    }

    @Test fun backgroundEndSkipsRestrictedGrantAndKeepsLaterPriority() = exercise(Case.AUTO_RESTRICTED)

    @Test fun backgroundEndReplaysQueuedOriginalBeforeCWhenBIsRestricted() = exercise(Case.REPLAY_BEFORE_C)

    @Test fun backgroundEndReplaysQueuedOriginalWhenOnlyBIsRestricted() = exercise(Case.REPLAY_ONLY)

    @Test fun directRestrictedSelectionFailsWithoutReplacingThePlayingSong() = exercise(Case.DIRECT_RESTRICTED)

    @Test fun backgroundEndDoesNotSkipAnOrdinaryDenial() = exercise(Case.AUTO_DENIED)

    @Test fun transientFocusReturnSkipsRestrictedSongExactlyOnce() = exercise(Case.FOCUS_RETURN)

    @Test fun pauseDuringRestrictedHandoffVetoesFocusResume() = exercise(Case.FOCUS_PAUSE)

    private suspend fun await(label: String, predicate: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(10_000) { Playback.state.first(predicate) } ?: error("Timed out waiting for $label")

    /** Hold actual transient focus until B's restricted reply has left the resolver.
     * Do not assume how the service stores the deferred result or labels the wait.
     */
    private suspend fun interruptHandoff(
        app: Application, pending: PlaybackState, pause: Boolean, deliver: suspend () -> Unit
    ) {
        val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { }
            .build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(focus))
            val held = await("transient focus loss with B pending") { it.interrupted || it.failed != null }
            assertTrue(held.interrupted && held.playWhenReady && !held.playing)
            assertEquals(pending.playbackTurn, held.playbackTurn)
            assertEquals(pending.pending, held.pending)
            deliver()
            assertNull("B's reply cancelled playback or advanced the queue before GAIN", withTimeoutOrNull(500) {
                Playback.state.first {
                    !it.interrupted || !it.playWhenReady || it.playing || it.current != pending.current ||
                        it.playbackTurn != pending.playbackTurn || it.upcoming != pending.upcoming ||
                        it.pending != null && it.pending != pending.pending
                }
            })
            if (pause) {
                Playback.toggle()
                val stopped = await("explicit pause during interruption") { !it.interrupted && !it.playWhenReady }
                assertFalse(stopped.playing)
                assertNull(stopped.pending)
            }
        } finally {
            audio.abandonAudioFocusRequest(focus)
        }
    }

    /** Only open the automatic-grant gate, as in PlaybackHandoverDeviceTest. No OS
     * connectivity changes and no real route token enter the fixture.
     */
    @Suppress("UNCHECKED_CAST")
    private fun simulatedRoute(token: Any): PreloadRoute<Any> {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        val service = ref.get() as PlaybackService
        check(Playback.isCurrent(service))
        val monitor = PlaybackService::class.java.getDeclaredField("monitor")
            .apply { isAccessible = true }.get(service) as PreloadMonitor
        return (checkNotNull(monitor.playbackRoute) as PreloadRoute<Any>).apply {
            check(!allowsPlayback(false))
            available(token)
            capabilities(token, online = true, unmetered = true, suspended = false, congested = false)
            access(token, denied = false)
            check(allowsPlayback(false))
        }
    }

    private fun exercise(case: Case) {
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun requireOffline() {
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(network.activeNetwork == null)
        }
        requireOffline()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                val original = checkNotNull(initial.current)
                val following = initial.queue.single { it != original }
                val blocked = Track("kg::999999999999:1", "合成授权结果", audioId = "999999999999", albumId = "1")
                // Remove C from the base queue too, so ordinary wraparound cannot hide a lost replay.
                val base = if (case == Case.REPLAY_ONLY) listOf(original) else initial.queue
                val replay = case == Case.REPLAY_BEFORE_C || case == Case.REPLAY_ONLY
                val priority = when (case) {
                    Case.REPLAY_BEFORE_C -> listOf(blocked, original, following)
                    Case.REPLAY_ONLY -> listOf(blocked, original)
                    else -> listOf(blocked, following, original)
                }
                val automatic = case != Case.DIRECT_RESTRICTED
                val token = Any()
                var route: PreloadRoute<Any>? = null
                val requested = CompletableDeferred<Unit>()
                val reply = CompletableDeferred<Unit>()
                val returned = CompletableDeferred<Unit>()
                val calls = AtomicInteger()
                val denial = "模拟普通权限拒绝"
                Playback.initialize(app) { track, _, fresh ->
                    check(calls.incrementAndGet() == 1 && track == blocked && !fresh)
                    check(session.isCurrentSession() && network.activeNetwork == null)
                    requested.complete(Unit)
                    reply.await()
                    if (case == Case.AUTO_DENIED) throw IllegalStateException(denial, ApiException.Denied())
                    try {
                        ApiPlayback(url = "", quality = "", access = "restricted").toPlaybackSource(cloud = false)
                    } finally {
                        returned.complete(Unit)
                    }
                }
                try {
                    Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                    Playback.playAll(base, if (case == Case.REPLAY_ONLY) 0 else initial.currentIndex)
                    val first = await("A playing") {
                        it.playing && it.current == original && it.pending == null && it.queue == base
                    }
                    Playback.enqueueNext(priority)
                    val queued = await("priority for $case") { it.playing && it.upcoming == priority }
                    assertEquals(base + blocked, queued.queue)
                    if (automatic) {
                        withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                        withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                        route = simulatedRoute(token)
                        Playback.seek(89_000)
                    } else {
                        Playback.play(blocked)
                    }
                    withTimeout(8_000) { requested.await() }
                    val pending = Playback.state.value
                    assertEquals(original, pending.current)
                    assertEquals(first.playbackTurn, pending.playbackTurn)
                    assertEquals(priority, pending.upcoming)
                    assertEquals(blocked, pending.pending)
                    assertTrue(pending.playWhenReady)
                    if (automatic) {
                        assertFalse(PlaybackDisplay.visible.value)
                        assertFalse(pending.playing)
                        assertEquals(TrackChange.AUTO, pending.previewChange)
                    }
                    requireOffline()
                    val pause = case == Case.FOCUS_PAUSE
                    if (case == Case.FOCUS_RETURN || pause) {
                        interruptHandoff(app, pending, pause) {
                            reply.complete(Unit)
                            withTimeout(3_000) { returned.await() }
                        }
                        assertEquals("B must not be resolved a second time", 1, calls.get())
                    } else reply.complete(Unit)
                    val result = if (pause) Playback.state.value else await("grant outcome") {
                        it.failed != null || it.pending == null && it.playing &&
                            (it.current != original || replay && it.playbackTurn != first.playbackTurn)
                    }
                    assertEquals(queued.queue, result.queue)
                    assertNull(result.pending)
                    if (pause) {
                        assertNull("Focus return overrode the user's pause", withTimeoutOrNull(1_100) {
                            Playback.state.first {
                                it.interrupted || it.playWhenReady || it.playing || it.pending != null ||
                                    it.current != original || it.playbackTurn != first.playbackTurn ||
                                    it.upcoming != priority || it.queue != queued.queue
                            }
                        })
                    } else if (replay) {
                        val remaining = if (case == Case.REPLAY_BEFORE_C) listOf(following) else emptyList()
                        assertNull(result.failed)
                        assertNull(result.error)
                        assertEquals(original, result.current)
                        assertEquals(first.currentIndex, result.currentIndex)
                        assertNotEquals(first.playbackTurn, result.playbackTurn)
                        assertEquals(TrackChange.AUTO, result.change)
                        assertEquals(remaining, result.upcoming)
                        assertTrue(result.playing && result.playWhenReady)
                        assertTrue("A must restart from the beginning", result.positionMs in 0L..3_000L)
                        await("replayed A advancing") {
                            assertEquals(result.playbackTurn, it.playbackTurn)
                            assertEquals(original, it.current)
                            assertEquals(remaining, it.upcoming)
                            assertNull(it.pending)
                            assertNull(it.failed)
                            it.playing && it.positionMs >= result.positionMs + 500L
                        }
                    } else if (case == Case.AUTO_RESTRICTED || case == Case.FOCUS_RETURN) {
                        assertEquals(following, result.current)
                        assertNotEquals(first.playbackTurn, result.playbackTurn)
                        assertEquals(TrackChange.AUTO, result.change)
                        assertEquals(listOf(original), result.upcoming)
                        assertTrue(result.playing && result.playWhenReady)
                        assertNull(result.failed)
                        assertNull(result.error)
                        await("C advancing") {
                            if (case == Case.FOCUS_RETURN) {
                                assertEquals("Focus return advanced twice", result.playbackTurn, it.playbackTurn)
                                assertEquals(following, it.current)
                                assertEquals(listOf(original), it.upcoming)
                                assertNull(it.pending)
                                assertFalse(it.interrupted)
                            }
                            it.playbackTurn == result.playbackTurn && it.playing && it.positionMs >= 500L
                        }
                    } else {
                        assertEquals(original, result.current)
                        assertEquals(first.playbackTurn, result.playbackTurn)
                        assertEquals(priority, result.upcoming)
                        assertEquals(blocked, result.failed)
                        assertFalse(result.error.isNullOrBlank())
                        if (automatic) {
                            assertEquals(denial, result.error)
                            assertFalse(result.playing || result.playWhenReady)
                        } else {
                            assertTrue(result.playing && result.playWhenReady)
                        }
                        assertNull(withTimeoutOrNull(500) {
                            Playback.state.first {
                                it.playbackTurn != first.playbackTurn || it.pending != null ||
                                    it.failed != blocked || it.upcoming != priority || it.playWhenReady == automatic
                            }
                        })
                    }
                    if (automatic) assertFalse(PlaybackDisplay.visible.value)
                    assertEquals(1, calls.get())
                    requireOffline()
                } finally {
                    withContext(NonCancellable) {
                        route?.lost(token)
                        reply.cancel()
                        try {
                            if (automatic) withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore queue") {
                                    it.playing && it.current == original && it.queue == initial.queue &&
                                        it.pending == null && it.upcoming.isEmpty()
                                }
                                Playback.toggle()
                                await("pause restored queue") { !it.playing && !it.playWhenReady }
                                Playback.seek(initial.positionMs)
                                await("restore position") { it.positionMs == initial.positionMs }
                                delay(350)
                            }
                        } finally {
                            if (session.isCurrentSession()) Playback.exitPlayback()
                            Playback.initialize(app, Catalog::resolve)
                            Catalog.applyPlaybackOptions()
                            delay(400)
                        }
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.upcoming, restored.upcoming)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
                assertEquals(1, calls.get())
                requireOffline()
            }
        }
    }
}
