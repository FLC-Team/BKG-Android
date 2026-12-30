package cn.flc.bk

import android.app.Application
import android.net.ConnectivityManager
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.CandidateLoad
import cn.flc.bk.player.Network
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackDisplay
import cn.flc.bk.player.PlaybackLoadStage
import cn.flc.bk.player.PlaybackService
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.PreloadMonitor
import cn.flc.bk.player.SilentPair
import cn.flc.bk.player.Track
import cn.flc.bk.player.TrackChange
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated emulator only. No real catalogue row, remote media, credentials or user files.
 * Restore the verified paused queue even when a service transition times out.
 */
@RunWith(AndroidJUnit4::class)
class LocalMatchPlaybackDeviceTest {
    private suspend fun await(stage: String, timeoutMs: Long = 8000, condition: (PlaybackState) -> Boolean) =
        withTimeoutOrNull(timeoutMs) { Playback.state.first(condition) } ?: run {
            val state = Playback.state.value
            error("$stage index=${state.currentIndex} playing=${state.playing} " +
                "match=${state.localMatch} localOnly=${state.localOnly} " +
                "stage=${state.loadStage} position=${state.positionMs} failed=${state.failed != null}")
        }

    /** Two catalogue IDs share the verified bytes. Neither the current decoder nor the other
     * ID can substitute for a fresh local check, including on a retry after the index changes.
     */
    private suspend fun strictSelection(
        initial: PlaybackState, track: Track, index: LocalMusicIndex, verifyIsolation: () -> Unit
    ) {
        verifyIsolation()
        Playback.playLocalMatch(track)
        val playing = await("local-only selection") { it.pending == null && it.playing && it.current == track }
        assertTrue(playing.localOnly && playing.localMatch)
        assertNull(playing.current?.uri)
        assertEquals(initial.currentIndex + 1, playing.currentIndex)
        assertEquals(initial.queue.toMutableList().apply { add(playing.currentIndex, track) }, playing.queue)
        Playback.toggle()
        await("pause local selection") { !it.playing && !it.playWhenReady && it.pending == null }
        Playback.seek(8_000)
        Playback.enqueueNext(initial.queue.first())
        val confirmed = await("paused checkpoint") {
            !it.playing && !it.playWhenReady && it.positionMs == 8_000L && it.upcoming == listOf(initial.queue.first())
        }
        verifyIsolation()
        index.update(true) {}
        assertFalse(mayHaveLocalAudio(track))
        assertNull(matchedLocalAudio(track))

        fun assertUnchanged(label: String, state: PlaybackState) {
            assertEquals(label, confirmed.queue, state.queue)
            assertEquals(label, confirmed.currentIndex, state.currentIndex)
            assertEquals(label, confirmed.upcoming, state.upcoming)
            assertEquals(label, confirmed.positionMs, state.positionMs)
            assertEquals(label, confirmed.playbackTurn, state.playbackTurn)
            assertTrue(label, state.localMatch && state.localOnly && !state.playing)
        }

        suspend fun refused(label: String, target: Track, select: () -> Unit) {
            verifyIsolation()
            select()
            // The running service publishes this synchronously. Check that retry actually
            // submitted another request before waiting for the same failure a second time.
            val pending = Playback.state.value
            assertEquals(label, target, pending.pending)
            assertTrue(label, pending.pendingLocalOnly)
            assertEquals(label, PlaybackLoadStage.RESOLVING, pending.loadStage)
            assertNull(label, pending.failed)
            assertUnchanged(label, pending)
            val rejected = await(label) { it.pending == null && it.failed == target }
            assertUnchanged(label, rejected)
            assertFalse(label, rejected.playWhenReady || rejected.pendingLocalOnly)
            assertNull(label, rejected.loadStage)
            assertTrue(label, rejected.error?.startsWith("本机匹配") == true)
        }

        val other = track.copy(id = "kg:${track.hash}:3402:71", audioId = "3402", fileId = "24").asPlaylistRow()
        refused("reselect after clear", track) { Playback.playLocalMatch(track) }
        refused("different row after clear", other) { Playback.playLocalMatch(other) }
        refused("retry after clear", other) { Playback.retry() }
        suspend fun rebuild() {
            verifyIsolation()
            assertEquals(LocalIndexResult(2, 0), index.update(false) {})
            withTimeout(5_000) { index.candidates.first { it?.files == 2 && it.recordings == 1 } }
            assertTrue(mayHaveLocalAudio(other))
        }
        rebuild()
        verifyIsolation()
        Playback.retry()
        val recovered = await("retry after rebuild") { it.pending == null && it.playing && it.current == other }
        assertTrue(recovered.localOnly && recovered.localMatch)
        assertNull(recovered.current?.uri)
        assertNull(recovered.failed)
        assertNotEquals(confirmed.playbackTurn, recovered.playbackTurn)
        assertEquals(confirmed.currentIndex + 1, recovered.currentIndex)
        assertEquals(confirmed.queue.toMutableList().apply { add(recovered.currentIndex, other) }, recovered.queue)
        assertEquals(confirmed.upcoming, recovered.upcoming)

        // The decoder goes away with the service. The confirmed row's restriction must not.
        Playback.toggle()
        await("pause before stop") { !it.playing && !it.playWhenReady }
        Playback.seek(6_000)
        await("checkpoint before stop") { it.positionMs == 6_000L }
        Playback.exitPlayback()
        val stopped = await("stop local selection") { !it.sessionActive && !it.localMatch }
        assertTrue(stopped.localOnly)
        assertEquals(6_000L, stopped.positionMs)
        assertEquals(other, stopped.current)
        delay(500)
        verifyIsolation()
        index.update(true) {}
        assertFalse(mayHaveLocalAudio(other))
        verifyIsolation()
        Playback.toggle()
        val unavailable = await("restart after clear") { it.pending == null && it.failed == other }
        assertTrue(unavailable.error?.startsWith("本机匹配") == true)
        assertTrue(unavailable.localOnly && !unavailable.localMatch)
        assertFalse(unavailable.playWhenReady || unavailable.playing)
        assertEquals(stopped.queue, unavailable.queue)
        assertEquals(stopped.currentIndex, unavailable.currentIndex)
        assertEquals(stopped.positionMs, unavailable.positionMs)
        assertEquals(stopped.upcoming, unavailable.upcoming)
        // The previous row still exists in the confirmed queue. Re-tapping it there during
        // the lookup (or after failure) must not silently turn the local choice into a grant.
        val at = stopped.queue.indexOf(track)
        check(at >= 0 && at != stopped.currentIndex)
        Playback.playLocalMatch(track)
        Playback.playAt(at)
        assertTrue("same pending row lost the local check", Playback.state.value.pendingLocalOnly)
        val again = await("queued tap") { it.pending == null && it.failed == track }
        assertTrue(again.error?.startsWith("本机匹配") == true)
        assertEquals(stopped.queue, again.queue)
        assertEquals(stopped.currentIndex, again.currentIndex)
        assertEquals(stopped.positionMs, again.positionMs)
        Playback.playAt(at)
        assertTrue("failed row lost the local check", Playback.state.value.pendingLocalOnly)
        await("queued tap after failure") { it.pending == null && it.failed == track }
        rebuild()
    }

    @Test fun strictMatchPreparesOnlyLocalNextAndConsumesItOnceInBackground() =
        exerciseStrictHandoff(gapless = false)

    @Test fun strictMatchJoinsIndexedCatalogueNextWithoutChangingItsIdentity() =
        exerciseStrictHandoff(gapless = true)

    /** Exercise a separate idle deck for a direct file and a shared timeline for a
     * second catalogue identity backed by the same verified silent bytes as A.
     */
    private fun exerciseStrictHandoff(gapless: Boolean) =
        withIndexedPair { scenario, initial, rows, _, verifyIsolation ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val screenOff = SilentPair.screenFixture != null
            val grants = AtomicInteger()
            Playback.initialize(app) { _, _, _ ->
                grants.incrementAndGet()
                error("Strict playback must not resolve an online successor early")
            }
            try {
                Playback.setOptions(preload = true, smooth = true, saveBattery = false,
                    gapless = gapless, skipTrailingSilence = false)
                val strict = rows.last()
                val successor = if (gapless) {
                    rows.first().copy(id = "kg:${strict.hash}:3403:71", title = "合成录音乙", audioId = "3403")
                        .also { check(it.recordingId != strict.recordingId && mayHaveLocalAudio(it)) }
                } else checkNotNull(initial.current)
                val later = initial.queue.single { it != initial.current }
                val online = Track("kg::999999999999:1", "合成在线候选", audioId = "999999999999", albumId = "1")
                check(!mayHaveLocalAudio(online))
                // The recording hash is present, but a 30 s discrepancy disqualifies both files.
                val stale = rows.first().copy(id = "kg:${strict.hash}:3404:71", audioId = "3404", durationMs = 120_000L)
                check(mayHaveLocalAudio(stale) && matchedLocalAudio(stale) == null)
                Playback.playLocalMatch(strict)
                val first = await("strict A") { it.playing && it.current == strict && it.pending == null }
                assertTrue(first.localOnly && first.localMatch)
                val priority = listOf(successor, later)
                val upcoming = listOf(stale, online) + priority
                Playback.enqueueNext(upcoming)
                val queued = await("stale, online, B, C") { it.upcoming == upcoming }
                withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.CREATED) }
                withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                verifyIsolation()
                if (screenOff) SilentPair.setAsleep(app, true)
                val ref = Playback::class.java.getDeclaredField("ownerRef")
                    .apply { isAccessible = true }.get(Playback) as WeakReference<*>
                val service = ref.get() as PlaybackService
                check(Playback.isCurrent(service))
                val staged = PlaybackService::class.java.getDeclaredField("staged").apply { isAccessible = true }
                val active = PlaybackService::class.java.getDeclaredField("active").apply { isAccessible = true }
                val originalDeck = active.get(service) as Player

                fun assertStrict(state: PlaybackState, upcoming: List<Track>) {
                    assertFalse(PlaybackDisplay.visible.value)
                    assertEquals(queued.queue, state.queue)
                    assertEquals(upcoming, state.upcoming)
                    assertEquals(first.playbackTurn, state.playbackTurn)
                    assertEquals(first.currentIndex, state.currentIndex)
                    assertEquals(strict, state.current)
                    assertTrue(state.localOnly && state.localMatch && state.playWhenReady)
                    assertNull(state.pending)
                    assertNull(state.failed)
                    assertEquals(0, grants.get())
                }

                // Only override the speculative budget. The real device stays offline and
                // even a regression can reach only the counting resolver above.
                val monitor = PlaybackService::class.java.getDeclaredField("monitor")
                    .apply { isAccessible = true }.get(service) as PreloadMonitor
                val conditions = PreloadMonitor::class.java.getDeclaredField("conditions").apply { isAccessible = true }
                val original = monitor.conditions
                check(original.network == Network.OFFLINE)
                try {
                    conditions.set(monitor, original.copy(network = Network.UNMETERED))
                    Playback.seek(70_500)
                    await("rejected index hint cannot fall back to online") {
                        assertStrict(it, upcoming)
                        check(Playback.preload.allows(stale, monitor.conditions))
                        it.playing && it.positionMs >= 72_500L && staged.get(service) == null
                    }
                    Playback.cancelNext(stale)
                    await("online, B, C") { it.upcoming == upcoming.drop(1) }
                    Playback.seek(74_000)
                    await("advance inside preload window") {
                        assertStrict(it, upcoming.drop(1))
                        check(Playback.preload.allows(online, monitor.conditions))
                        assertNull("online row prepared before the boundary", staged.get(service))
                        it.playing && it.positionMs >= 76_200L
                    }
                } finally {
                    conditions.set(monitor, original)
                }
                verifyIsolation()
                Playback.cancelNext(online)
                await("B, C priority") { it.upcoming == priority }
                // Press the system key while B is being prepared. A pause must withdraw
                // the speculative audio without consuming B or changing the audible row.
                suspend fun pauseAndResume(expected: PlaybackState) {
                    fun sameTurn(state: PlaybackState) {
                        assertEquals(expected.current, state.current)
                        assertEquals(expected.playbackTurn, state.playbackTurn)
                        assertEquals(expected.upcoming, state.upcoming)
                        assertEquals(expected.localOnly, state.localOnly)
                        assertNull(state.failed)
                        assertNull(state.pending)
                        assertFalse(PlaybackDisplay.visible.value)
                    }
                    SilentPair.systemHeadset(app)
                    val paused = await("headset pauses") {
                        sameTurn(it)
                        !it.playing && !it.playWhenReady
                    }
                    assertNull(staged.get(service))
                    delay(750)
                    val held = Playback.state.value
                    sameTurn(held)
                    assertTrue(held.sessionActive && !held.playWhenReady && !held.playing)
                    SilentPair.systemHeadset(app)
                    await("headset resumes the same row") {
                        sameTurn(it)
                        it.playing && it.positionMs >= paused.positionMs + 500
                    }
                    assertFalse(app.getSystemService(PowerManager::class.java)!!.isInteractive)
                }
                if (screenOff) {
                    val playing = await("B reserved before headset pause") {
                        assertStrict(it, priority)
                        it.playing && staged.get(service) != null && (!gapless || originalDeck.mediaItemCount == 2)
                    }
                    pauseAndResume(playing)
                }
                Playback.seek(84_000)
                // A and both priority rows must still be intact while B is prepared.
                val prepared = withTimeoutOrNull(4_500) {
                    var ready: Player? = null
                    while (ready == null) {
                        delay(40)
                        val state = Playback.state.value
                        assertStrict(state, priority)
                        val candidate = staged.get(service) as? CandidateLoad<*> ?: continue
                        assertTrue(candidate.preview)
                        assertEquals(successor, (candidate.request as PlaybackService.Request).choice.track)
                        if (gapless) {
                            if (!state.playing || originalDeck.mediaItemCount != 2) continue
                            assertEquals(0, originalDeck.currentMediaItemIndex)
                            assertNotEquals(originalDeck.currentMediaItem?.mediaId, originalDeck.getMediaItemAt(1).mediaId)
                            assertEquals(strict.title, originalDeck.getMediaItemAt(1).mediaMetadata.title.toString())
                            assertNull(Playback.qualityTarget(state))
                            assertTrue(state.positionMs in 84_000L..89_000L)
                            ready = originalDeck
                            continue
                        }
                        val decoder = candidate.javaClass.getDeclaredField("player")
                            .apply { isAccessible = true }.get(candidate) as? Player ?: continue
                        if (state.playing && decoder.playbackState == Player.STATE_READY) {
                            assertFalse(decoder.playWhenReady || decoder.isPlaying)
                            assertTrue(state.positionMs in 84_000L..89_000L)
                            ready = decoder
                        }
                    }
                    ready
                } ?: error("B was not prepared before A ended (gapless=$gapless)")
                val joinedId = if (gapless) prepared.getMediaItemAt(1).mediaId else null
                val second = await("automatic B") { it.current == successor && it.pending == null && it.playing }
                assertSame("the prepared decoder must be retained", prepared, active.get(service))
                if (gapless) {
                    assertEquals(1, prepared.mediaItemCount)
                    assertEquals(joinedId, prepared.currentMediaItem?.mediaId)
                    assertEquals(successor.title, prepared.currentMediaItem?.mediaMetadata?.title.toString())
                    assertNull(second.current?.uri)
                    assertNotNull(Playback.qualityTarget(second))
                }
                assertEquals(first.playbackTurn + 1, second.playbackTurn)
                assertEquals(TrackChange.AUTO, second.change)
                val advancing = await("B advancing in background") {
                    assertEquals(second.playbackTurn, it.playbackTurn)
                    assertEquals(queued.queue, it.queue)
                    assertEquals(listOf(later), it.upcoming)
                    assertEquals(successor, it.current)
                    assertNull(it.pending)
                    assertNull(it.failed)
                    assertFalse(it.localOnly || PlaybackDisplay.visible.value)
                    assertEquals(gapless, it.localMatch)
                    it.playing && it.positionMs >= 1_100L
                }
                if (screenOff) pauseAndResume(advancing)
                assertEquals(0, grants.get())
                verifyIsolation()
            } finally {
                withContext(NonCancellable) {
                    try {
                        if (screenOff) SilentPair.setAsleep(app, false)
                        withContext(Dispatchers.IO) { scenario.moveToState(Lifecycle.State.RESUMED) }
                    } finally {
                        Playback.initialize(app, Catalog::resolve)
                        Catalog.applyPlaybackOptions()
                    }
                }
            }
        }

    @Test fun offlineCatalogueQueueKeepsBothOccurrencesAcrossServiceRestart() =
        withIndexedPair { _, initial, rows, index, verifyIsolation ->
            val fixture = rows.first()
            strictSelection(initial, rows.last(), index, verifyIsolation)
            verifyIsolation()
            Playback.playAll(rows)
            val playing = await("matched first") {
                it.playing && it.localMatch && it.pending == null && it.currentIndex == 0
            }
            assertEquals(rows, playing.queue)
            assertFalse(playing.localOnly)
            assertNull(playing.current?.uri)
            Playback.toggle()
            await("pause") { !it.playing && !it.playWhenReady && it.localMatch }
            Playback.next()
            val next = await("matched next") {
                it.pending == null && it.playWhenReady && it.playing && it.currentIndex == 1 && it.localMatch
            }
            assertEquals(rows, next.queue)
            Playback.exitPlayback()
            await("stop") { !it.sessionActive && !it.localMatch }
            delay(500)
            verifyIsolation()
            Playback.toggle()
            val resumed = await("restart") { it.playing && it.localMatch && it.currentIndex == 1 }
            assertEquals(rows, resumed.queue)
            Playback.playAll(listOf(fixture))
            await("only track") { it.playing && it.localMatch && it.queue == listOf(fixture) }
            index.update(true) {}
            withTimeout(5000) { index.candidates.first { it?.files == 0 } }
            assertTrue(Playback.state.value.localMatch && Playback.state.value.playing)
            assertFalse(mayHaveLocalAudio(fixture))
            assertNull(matchedLocalAudio(fixture))
            verifyIsolation()
            val turn = Playback.state.value.playbackTurn
            Playback.seek(88_500)
            // This is a normal catalogue play. Once the index is cleared the next
            // automatic grant waits up to 10 s for a route, even in airplane mode.
            val waiting = await("offline continuation after clear") {
                it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK
            }
            assertFalse(waiting.playing)
            assertEquals(turn, waiting.playbackTurn)
            assertEquals(listOf(fixture), waiting.queue)
            val ended = await("no replay after clear", timeoutMs = 13_000) {
                assertFalse("cleared match must not restart", it.playing)
                assertEquals(turn, it.playbackTurn)
                it.failed == fixture && it.pending == null && !it.playing
            }
            assertEquals(listOf(fixture), ended.queue)
        }

    /** Both exercises own only a temporary guest index and restore the same verified queue. */
    private fun withIndexedPair(
        exercise: suspend (ActivityScenario<MainActivity>, PlaybackState, List<Track>, LocalMusicIndex, () -> Unit) -> Unit
    ) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("indexFixture") == "silent-pair")
        SilentPair.requireEmulator()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun requireOffline() {
            check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(context.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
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
                val hash = checkNotNull(context.localFingerprint(files.first())).hash
                val fixture = Track("kg:$hash:3401:71", "测试录音", durationMs = 90_000,
                    hash = hash, audioId = "3401", albumId = "71")
                val rows = listOf(fixture, fixture.copy(fileId = "23").asPlaylistRow())
                var started = false
                try {
                    assertEquals(LocalIndexResult(2, 0), index.update(false) {})
                    withTimeout(5000) { index.candidates.first { it?.files == 2 && it.recordings == 1 } }
                    assertTrue(rows.all { mayHaveLocalAudio(it) })
                    val snapshot = index.candidates.value
                    check(Playback.matches.reject(fixture))
                    assertFalse(Playback.matches.canTry(fixture))
                    // An explicit rescan of unchanged files must retire even a transient decoder rejection.
                    index.update(false) {}
                    withTimeout(5000) { index.candidates.first { it != null && it !== snapshot } }
                    assertTrue(Playback.matches.canTry(fixture))
                    requireOffline()
                    started = true
                    exercise(scenario, initial, rows, index) {
                        requireOffline()
                        check(session.isCurrentSession())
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
                            if (session.isCurrentSession()) {
                                Playback.exitPlayback()
                                index.update(true) {}
                                delay(500)
                            }
                        }
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertEquals(initial.upcoming, restored.upcoming)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive || restored.localOnly)
                assertEquals(files, Catalog.db.localTracks())
                assertTrue(Catalog.db.localIndex("guest").first().isEmpty())
                requireOffline()
            }
        }
    }
}
