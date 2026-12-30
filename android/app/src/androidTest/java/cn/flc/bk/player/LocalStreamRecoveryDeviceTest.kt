package cn.flc.bk.player

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.LocalIndexResult
import cn.flc.bk.MainActivity
import cn.flc.bk.localFingerprint
import cn.flc.bk.mayHaveLocalAudio
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Offline guest emulator only. Both decks read verified silent files. Simulate the confirmed
 * source's origin and a timeout on ExoPlayer's playback thread, never an HTTP connection.
 * The error listener, index and file checks, replacement decoder and cancellation are real.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class LocalStreamRecoveryDeviceTest {
    private enum class Action { RECOVER, SWITCH, PAUSE, INDEX_CHANGED, FILE_FAILED, INTERRUPTED, CANCEL_INTERRUPTED }

    private class Fallback {
        val grants = AtomicInteger()
        var authorizedFile: String? = null
    }

    private suspend fun await(label: String, condition: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(8_000) { Playback.state.first(condition) } ?: run {
            val s = Playback.state.value
            error("$label index=${s.currentIndex} position=${s.positionMs} stage=${s.loadStage} " +
                "playing=${s.playing} requested=${s.playWhenReady} local=${s.localMatch} failed=${s.failed != null}")
        }

    private fun owner(): PlaybackService {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        return (ref.get() as PlaybackService).also { check(Playback.isCurrent(it)) }
    }

    private fun PlaybackService.deck() = PlaybackService::class.java.getDeclaredField("active")
        .apply { isAccessible = true }.get(this) as ExoPlayer

    @Suppress("UNCHECKED_CAST")
    private fun PlaybackService.offlineRoute(): PreloadRoute<Any> {
        val monitor = PlaybackService::class.java.getDeclaredField("monitor")
            .apply { isAccessible = true }.get(this) as PreloadMonitor
        return (checkNotNull(monitor.playbackRoute) as PreloadRoute<Any>).also {
            check(!it.allowsPlayback(false))
        }
    }

    /** Fail an already advancing replacement decoder during a real focus interruption.
     * A new default route can become usable first. The grant still belongs to the
     * same recording and must wait for GAIN unless the listener has since paused.
     */
    private suspend fun interruptedFailure(
        service: PlaybackService, pause: Boolean, fallback: Fallback, verified: List<String>,
        unchanged: (PlaybackState) -> Boolean
    ) {
        val audio = checkNotNull(service.getSystemService(AudioManager::class.java))
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { }
            .build()
        val player = service.deck()
        val replacement = verified.first { it != player.currentMediaItem?.localConfiguration?.uri?.toString() }
        val route = service.offlineRoute()
        val token = Any()
        val before = Playback.state.value
        val song = checkNotNull(before.current)
        try {
            val checkpoint: Long
            try {
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(focus))
                val stopped = await("interrupt recovered file") { it.interrupted && !it.playing || it.failed != null }
                assertTrue(unchanged(stopped) && stopped.playWhenReady && stopped.localMatch && stopped.pending == null)
                check(service.deck() === player && !player.isPlaying)
                val position = player.currentPosition
                val code = PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                player.createMessage { _, _ ->
                    throw ExoPlaybackException.createForSource(IOException("synthetic interrupted file failure"), code)
                }.send()
                val pending = await("network fallback during focus loss") {
                    it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null || !it.playWhenReady
                }
                assertEquals(code, player.playerError?.errorCode)
                checkpoint = pending.positionMs
                fun waiting(s: PlaybackState) = unchanged(s) && s.interrupted && s.playWhenReady && !s.playing &&
                    !s.localMatch && s.pending == song && s.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK &&
                    s.positionMs == checkpoint
                assertTrue("Lost pending fallback: requested=${pending.playWhenReady} interrupted=${pending.interrupted} " +
                    "stage=${pending.loadStage} failed=${pending.failed != null}", waiting(pending))
                assertTrue(checkpoint in (position - 200L)..(position + 250L))
                assertFalse(Playback.matches.canTry(song))
                route.available(token)
                route.access(token, denied = false)
                route.capabilities(token, online = true, unmetered = true, suspended = false, congested = false)
                check(route.allowsPlayback(true))
                assertNull("Validation overrode the focus interruption", withTimeoutOrNull(500) {
                    Playback.state.first { !waiting(it) }
                })
                assertEquals(0, fallback.grants.get())
                if (pause) {
                    Playback.toggle()
                    val paused = await("cancel fallback") { !it.playWhenReady && it.pending == null }
                    assertTrue(unchanged(paused) && !paused.playing && !paused.interrupted &&
                        paused.positionMs == checkpoint && paused.loadStage == null)
                } else {
                    fallback.authorizedFile = replacement
                }
            } finally {
                audio.abandonAudioFocusRequest(focus)
            }
            if (pause) {
                // An empty service can retire the turn after pause. The queue and
                // checkpoint survive even after the failed decoder is released.
                assertNull("Focus gain resurrected a cancelled fallback", withTimeoutOrNull(1_100) {
                    Playback.state.first {
                        it.playing || it.playWhenReady || it.interrupted || it.failed != null || it.pending != null ||
                            it.loadStage != null || it.positionMs != checkpoint || it.current != song ||
                            it.queue != before.queue || it.upcoming != before.upcoming || it.currentIndex != before.currentIndex
                    }
                })
                assertEquals(0, fallback.grants.get())
            } else {
                val start = SystemClock.elapsedRealtime()
                val resumed = await("focus return renews stream") { it.playing || it.failed != null }
                assertTrue(unchanged(resumed) && resumed.playing && resumed.playWhenReady && !resumed.interrupted &&
                    resumed.pending == null && resumed.loadStage == null)
                val elapsed = SystemClock.elapsedRealtime() - start
                assertTrue(resumed.positionMs in (checkpoint - 200)..(checkpoint + elapsed + 500))
                assertNotSame(player, service.deck())
                assertEquals(replacement, service.deck().currentMediaItem?.localConfiguration?.uri?.toString())
                val advanced = await("renewed stream advances") { it.positionMs >= resumed.positionMs + 350 || !it.playing }
                assertTrue(unchanged(advanced) && advanced.playing && advanced.pending == null)
                assertEquals(1, fallback.grants.get())
            }
        } finally {
            fallback.authorizedFile = null
            route.lost(token)
        }
    }

    private suspend fun exercise(
        action: Action, queue: List<Track>, scenario: ActivityScenario<MainActivity>, fallback: Fallback
    ) {
        val recording = queue.first()
        val verified = queue.drop(1).map { checkNotNull(it.uri) }
        val previousTurn = Playback.state.value.playbackTurn
        Playback.playAll(queue)
        await("$action initial match") {
            it.playbackTurn != previousTurn && it.playing && it.queue == queue && it.currentIndex == 0 &&
                it.pending == null && it.localMatch && !it.localOnly
        }
        Playback.enqueueNext(queue.last())
        val service = owner()
        val original = service.deck()
        check(original.currentMediaItem?.localConfiguration?.uri?.toString() in verified)
        // Leave the catalogue row, confirmed preference, decoder clock and real local index intact.
        PlaybackService::class.java.getDeclaredField("localMatch")
            .apply { isAccessible = true }.setBoolean(service, false)
        Playback.seek(8_000)
        val before = await("$action stream") {
            it.playing && !it.localMatch && it.current == recording && it.pending == null &&
                it.positionMs >= 8_250 && it.upcoming == listOf(queue.last())
        }
        val preference = Playback.quality.value
        val sentFrom = SystemClock.elapsedRealtime()
        withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
        withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
        val sent = SystemClock.elapsedRealtime()
        val code = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        original.createMessage { _, _ ->
            throw ExoPlaybackException.createForSource(IOException("synthetic timeout"), code)
        }.send()

        // Observe on the main looper and act in that same turn, before the verified file can
        // return from IO. A network wait here means the service skipped the available copy.
        val repair = await("$action repair") { it.pending != null || it.failed != null }
        assertTrue(original.playerError?.errorCode == code)
        assertTrue("Expected a same-track repair, stage=${repair.loadStage}",
            repair.pending == recording && repair.playWhenReady && !repair.localMatch &&
                repair.loadStage == PlaybackLoadStage.CHECKING_LOCAL)
        fun unchanged(s: PlaybackState) = s.current == recording && s.currentIndex == 0 &&
            s.playbackTurn == before.playbackTurn && s.seekRevision == before.seekRevision &&
            s.queueRevision == before.queueRevision && s.queue == queue && s.upcoming == before.upcoming &&
            !s.localOnly && s.failed == null && s.error == null
        assertTrue(unchanged(repair))
        suspend fun checkOnlineWait() {
            val waiting = await("bounded online fallback") {
                it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK || it.failed != null
            }
            assertTrue(unchanged(waiting) && !waiting.localMatch && waiting.playWhenReady && !waiting.playing)
            assertNull("request escaped the offline gate", withTimeoutOrNull(500) {
                Playback.state.first { it.loadStage != PlaybackLoadStage.WAITING_FOR_NETWORK || it.playing || !unchanged(it) }
            })
            Playback.toggle()
            await("cancel network retry") { !it.playWhenReady && !it.playing && it.pending == null }
        }
        when (action) {
            Action.RECOVER, Action.FILE_FAILED, Action.INTERRUPTED, Action.CANCEL_INTERRUPTED -> {
                val resumed = await("local handoff") {
                    it.pending == null && it.playing || it.failed != null ||
                        it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK
                }
                assertTrue("Expected offline resumption, stage=${resumed.loadStage}",
                    unchanged(resumed) && resumed.localMatch && resumed.playing && resumed.playWhenReady)
                val elapsed = SystemClock.elapsedRealtime() - sentFrom
                assertTrue(resumed.positionMs in (before.positionMs - 250)..(before.positionMs + elapsed + 500))
                assertTrue(resumed.positionMs in (repair.positionMs - 100)..(repair.positionMs + SystemClock.elapsedRealtime() - sent + 250))
                assertEquals(preference, Playback.quality.value)
                assertTrue(resumed.qualityStatus(recording).startsWith("本机文件 · "))
                assertTrue(Playback.isCurrent(service) && service.deck() !== original)
                assertTrue(service.deck().currentMediaItem?.localConfiguration?.uri?.toString() in verified)
                val advanced = await("replacement clock") { it.positionMs >= resumed.positionMs + 350 }
                assertTrue(unchanged(advanced) && advanced.playing && advanced.localMatch && advanced.pending == null)
                val event = Playback.events.snapshot().last()
                assertTrue(event.background && event.reason == PlaybackReason.LOCAL_RECOVERED)
                if (action == Action.FILE_FAILED) {
                    service.deck().createMessage { _, _ ->
                        throw ExoPlaybackException.createForSource(IOException("synthetic file failure"),
                            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
                    }.send()
                    checkOnlineWait()
                    assertFalse(Playback.matches.canTry(recording))
                } else if (action == Action.INTERRUPTED || action == Action.CANCEL_INTERRUPTED) {
                    interruptedFailure(service, action == Action.CANCEL_INTERRUPTED, fallback, verified, ::unchanged)
                }
            }
            Action.INDEX_CHANGED -> {
                // Deliver the same invalidation as the index collector before
                // the IO result returns. A second lookup could match stale bytes.
                Playback.localIndexChanged()
                checkOnlineWait()
            }
            Action.SWITCH -> {
                Playback.playAt(1)
                val selected = await("new selection") {
                    it.currentIndex == 1 && it.playing && it.pending == null && !it.localMatch
                }
                assertTrue(selected.current == queue[1] && selected.queue == queue &&
                    selected.playbackTurn != before.playbackTurn)
                assertTrue("Late recovery replaced the user's selection", withTimeoutOrNull(1_000) {
                    Playback.state.first {
                        it.playbackTurn != selected.playbackTurn || it.currentIndex != 1 || it.localMatch ||
                            it.pending != null || it.failed != null || !it.playWhenReady || !it.playing
                    }
                } == null)
            }
            Action.PAUSE -> {
                Playback.toggle()
                val paused = await("cancel repair") { !it.playWhenReady && !it.playing && it.pending == null }
                assertTrue(paused.current == recording && paused.queue == queue &&
                    paused.upcoming == before.upcoming && !paused.localMatch)
                assertTrue("Recovery outlived pause", withTimeoutOrNull(1_100) {
                    Playback.state.first {
                        it.playing || it.playWhenReady || it.pending != null || it.localMatch || it.current != recording
                    }
                } == null)
            }
        }
        assertFalse(PlaybackDisplay.visible.value)
    }

    @Test fun confirmedStreamRecoversLocallyAndRespectsPauseAndSelection() =
        runActions(Action.RECOVER, Action.SWITCH, Action.PAUSE, Action.INDEX_CHANGED, Action.FILE_FAILED)

    @Test fun recoveredFileFailureWaitsForFocusBeforeRenewingTheStream() = runActions(Action.INTERRUPTED)

    @Test fun pauseAfterRecoveredFileFailureCancelsRenewalDuringFocusLoss() = runActions(Action.CANCEL_INTERRUPTED)

    private fun runActions(vararg actions: Action) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("indexFixture") == "silent-pair")
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        fun requireOffline() {
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
        }
        requireOffline()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking(Dispatchers.Main) {
                val initial = await("restore") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                val index = session.localAudio
                check(session.owner == "guest" && session.login == null)
                check(Catalog.db.localIndex("guest").first().isEmpty())
                val files = Catalog.db.localTracks()
                check(files.size == 2 && files.all { row ->
                    initial.queue.any { it.id == row.id && it.uri == row.uri }
                })
                val hash = checkNotNull(app.localFingerprint(files.first())).hash
                val recording = Track("kg:$hash:3401:71", "合成断流", durationMs = 90_000,
                    hash = hash, audioId = "3401", albumId = "71")
                val fallback = Fallback()
                val preference = Playback.quality.value
                var started = false
                try {
                    assertEquals(LocalIndexResult(2, 0), index.update(false) {})
                    withTimeout(5_000) { index.candidates.first { it?.files == 2 && it.recordings == 1 } }
                    check(mayHaveLocalAudio(recording) && session.isCurrentSession())
                    Playback.initialize(app) { target, quality, fresh ->
                        val count = fallback.grants.incrementAndGet()
                        requireOffline()
                        check(session.isCurrentSession() && target == recording && quality == preference && !fresh)
                        check(count == 1 && !Playback.state.value.interrupted)
                        // Only an explicitly authorized renewal can use the other verified
                        // WAV in place of online bytes. No real request or URI leaves the app.
                        PlaybackSource(checkNotNull(fallback.authorizedFile) { "Unexpected online grant" }, localMatch = true)
                    }
                    started = true
                    Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
                    for (action in actions) {
                        requireOffline()
                        check(session.isCurrentSession())
                        try {
                            exercise(action, listOf(recording) + initial.queue, scenario, fallback)
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                        }
                        assertEquals(if (action == Action.INTERRUPTED) 1 else 0, fallback.grants.get())
                    }
                } finally {
                    withContext(NonCancellable) {
                        try {
                            if (started && session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore files") {
                                    it.playing && it.queue == initial.queue && it.currentIndex == initial.currentIndex &&
                                        it.pending == null && it.upcoming.isEmpty() && !it.localMatch && !it.localOnly
                                }
                                Playback.toggle()
                                await("pause files") { !it.playing && !it.playWhenReady }
                                Playback.seek(initial.positionMs)
                                await("restore position") { it.positionMs == initial.positionMs }
                                delay(350)
                            }
                        } finally {
                            if (started) {
                                if (session.isCurrentSession()) Playback.exitPlayback()
                                Playback.initialize(app, Catalog::resolve)
                                Catalog.applyPlaybackOptions()
                            }
                            if (session.isCurrentSession()) {
                                index.update(true) {}
                                delay(500)
                            }
                        }
                    }
                }
                val restored = Playback.state.value
                assertTrue(restored.queue == initial.queue && restored.upcoming == initial.upcoming)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive || restored.localOnly)
                assertTrue(files == Catalog.db.localTracks())
                assertTrue(Catalog.db.localIndex("guest").first().isEmpty())
                requireOffline()
            }
        }
    }
}
