package cn.flc.bk.player

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.BrowseModel
import cn.flc.bk.Kind
import cn.flc.bk.MainActivity
import cn.flc.bk.Results
import cn.flc.bk.Sheet
import java.security.MessageDigest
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
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo

/** Opt-in service integration on a disposable Android emulator. The fixture is two copies of
 * a 90 s mono, 16 kHz/16 bit silent WAV. Verify every byte and all queue entries before play.
 * The exercise changes the fixture's position, never the user's media or account.
 */
internal object SilentPair {
    fun requireEmulator() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("playbackFixture") == "silent-pair")
        check(Build.HARDWARE == "ranchu" && Build.SUPPORTED_ABIS.contains("x86_64"))
    }

    /** Only opt-in tests on the disposable guest can change the display or dispatch global keys. */
    val screenFixture get() = InstrumentationRegistry.getArguments().getString("mediaButtonFixture")
        ?.takeIf { it == "system-sleep" || it == "peer-sleep" }

    private fun screenAutomation(): android.app.UiAutomation {
        requireEmulator()
        check(screenFixture != null)
        return InstrumentationRegistry.getInstrumentation().uiAutomation
    }

    suspend fun setAsleep(app: Context, asleep: Boolean) = withContext(Dispatchers.IO) {
        val automation = screenAutomation()
        val power = checkNotNull(app.getSystemService(PowerManager::class.java))
        if (asleep) check(power.isInteractive)
        val key = if (asleep) "KEYCODE_SLEEP" else "KEYCODE_WAKEUP"
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input keyevent $key"))
            .use { it.readBytes() }
        withTimeout(3_000) { while (power.isInteractive == asleep) delay(40) }
    }

    /** Let Android choose the recipient. Only the known, paused guest peer may coexist with BK. */
    suspend fun systemHeadset(app: Context) = withContext(Dispatchers.IO) {
        val automation = screenAutomation()
        check(!app.getSystemService(PowerManager::class.java)!!.isInteractive)
        val state = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("dumpsys media_session"))
            .bufferedReader().use { it.readText() }
        check(state.contains("Media button session is ${app.packageName}/")) { "BK no longer owns media keys" }
        if (screenFixture == "peer-sleep") {
            check("Sessions Stack - have 2 sessions:" in state && "cn.flc.bk.peerprobe/BKPeer/" in state)
            val peer = state.substringAfter("package=cn.flc.bk.peerprobe", "").substringBefore("package=")
            check("state=PlaybackState {state=PAUSED(2)" in peer) { "Expected a paused silent peer" }
        } else check("Sessions Stack - have 1 sessions:" in state) { "Expected a single guest media session" }
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("cmd media_session dispatch headsethook"))
            .use { it.readBytes() }
        Unit
    }

    suspend fun verify(initial: PlaybackState) {
        check(Catalog.owner == "guest" && !initial.playWhenReady && !initial.playing && !initial.sessionActive)
        check(initial.mode == PlayMode.LOOP && initial.upcoming.isEmpty() && initial.pending == null)
        check(initial.queue.size == 2 && initial.current != null)
        check(initial.queue.map { it.title }.toSet() == setOf("BK-Silence", "BK-Second"))
        withContext(Dispatchers.IO) {
            for (track in initial.queue) {
                // A relinked library row could silently replace the URI checked below.
                check(track.uri != null && Catalog.db.currentLocalUri(track) == null)
                verifyFixture(track)
            }
        }
        check(Catalog.owner == "guest" && initial == Playback.state.value)
    }

    private fun verifyFixture(track: Track) {
        val uri = Uri.parse(requireNotNull(track.uri))
        check(uri.scheme == "content" && uri.authority in setOf("media", "com.android.providers.media.documents",
            "com.android.externalstorage.documents"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val digest = MessageDigest.getInstance("SHA-256")
        checkNotNull(context.contentResolver.openInputStream(uri)).use { source ->
            val block = ByteArray(8192)
            var bytes = 0
            while (true) {
                val size = source.read(block)
                if (size == -1) break
                bytes += size
                check(size > 0 && bytes <= 2_880_044)
                digest.update(block, 0, size)
            }
            check(bytes == 2_880_044)
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } ==
            "0bd4e4bab7c0927f8da6d9f75c3bb51515ac36d2c762aba72df8f7585cd4519a")
    }
}

@RunWith(AndroidJUnit4::class)
class PlaybackQueueDeviceTest {
    private suspend fun await(label: String, condition: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(8_000) { Playback.state.first(condition) } ?: run {
            val state = Playback.state.value
            error("$label: index=${state.currentIndex}, position=${state.positionMs}, " +
                "playing=${state.playing}, requested=${state.playWhenReady}, interrupted=${state.interrupted}, " +
                "failed=${state.failed != null}, pending=${state.pending != null}")
        }

    /** While B is being resolved, A has already ended. Pause clears the decoder's
     * playWhenReady. An explicit resume belongs to the surviving row if a seek cancels B.
     * Drive all three commands in one main-loop turn, without racing the second decoder.
     */
    @Test fun seekBackDuringAutomaticHandoffHonorsTheLatestPauseOrResume() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                try {
                    Playback.setOptions(preload = false, smooth = false)
                    Playback.playAt(initial.currentIndex)
                    val start = await("verified playback") { it.playing && it.current == original }
                    for (resume in listOf(false, true)) {
                        if (!Playback.state.value.playWhenReady) Playback.toggle()
                        await("original advancing") { it.playing && it.current == original }
                        Playback.seek(88_000)
                        val end = await("automatic handoff") { it.pending == other && !it.playing }
                        assertTrue(end.playWhenReady && !end.interrupted)
                        assertEquals(start.playbackTurn, end.playbackTurn)
                        Playback.toggle()
                        assertFalse(Playback.state.value.playWhenReady)
                        if (resume) Playback.toggle()
                        assertEquals(resume, Playback.state.value.playWhenReady)
                        assertEquals(other, Playback.state.value.pending)
                        Playback.seek(8_000)
                        val retained = Playback.state.value
                        assertNull(retained.pending)
                        assertEquals(end.seekRevision + 1, retained.seekRevision)
                        assertEquals(start.playbackTurn, retained.playbackTurn)
                        assertEquals(resume, retained.playWhenReady)
                        if (resume) {
                            val moving = await("resumed A must advance after B is cancelled") {
                                it.playing && it.positionMs in 8_300L..14_000L
                            }
                            assertEquals(start.playbackTurn, moving.playbackTurn)
                            assertEquals(original, moving.current)
                            assertNull(moving.pending)
                        } else {
                            assertNull(withTimeoutOrNull(500) {
                                Playback.state.first { it.playing || it.playWhenReady || it.pending != null ||
                                    it.current != original || it.positionMs != 8_000L }
                            })
                        }
                    }
                } finally {
                    try {
                        if (Playback.state.value.current != original || Playback.state.value.pending != null) {
                            Playback.playAt(initial.currentIndex)
                        }
                        if (Playback.state.value.playWhenReady) Playback.toggle()
                        await("restore paused row") { it.current == original && it.pending == null && !it.playing }
                        Playback.seek(initial.positionMs)
                    } finally {
                        Playback.exitPlayback()
                        Catalog.applyPlaybackOptions()
                        delay(400)
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
            }
        }
    }

    /** Both bursts run on the main thread before any candidate can confirm. Reaching the
     * original row on the second tap must not make a third tap disappear in a two-row queue.
     */
    @Test fun rapidShuffleWrapsAcrossPausedCandidates() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                try {
                    // A newer pause must win over the play intent of every pending navigation.
                    Playback.next()
                    Playback.toggle()
                    await("silent deck") { it.current == other && it.pending == null && it.sessionActive }
                    Playback.cycleMode()
                    Playback.cycleMode()
                    assertEquals(PlayMode.SHUFFLE, Playback.state.value.mode)
                    for (forward in listOf(true, false)) {
                        val live = Playback.state.value
                        val target = if (forward) original else other
                        assertEquals(if (forward) other else original, live.current)
                        assertEquals(target, previewNeighbour(live, if (forward) 1 else -1))
                        repeat(3) { tap ->
                            if (forward) Playback.next() else Playback.previous()
                            val state = Playback.state.value
                            assertEquals("Candidate at tap ${tap + 1}, forward=$forward",
                                if (tap == 1) live.current else target, state.pending)
                            assertEquals(live.playbackTurn, state.playbackTurn)
                            assertEquals(live.current, state.current)
                            assertFalse(state.playing)
                            assertTrue(state.playWhenReady)
                        }
                        Playback.toggle()
                        val accepted = await("last shuffle tap") { it.pending == null && it.current == target }
                        assertNotEquals(live.playbackTurn, accepted.playbackTurn)
                        assertEquals(if (forward) TrackChange.SHUFFLE else TrackChange.PREVIOUS, accepted.change)
                        assertFalse(accepted.playing || accepted.playWhenReady)
                        assertNull(accepted.failed)
                    }
                } finally {
                    try {
                        if (Playback.state.value.playWhenReady) Playback.toggle()
                        // Let any candidate finish before using loop mode to restore the original row.
                        await("settled") { it.pending == null }
                        repeat(2) { if (Playback.state.value.mode != PlayMode.LOOP) Playback.cycleMode() }
                        if (Playback.state.value.current != original) {
                            Playback.next()
                            Playback.toggle()
                        }
                        await("restore paused row") { it.current == original && it.pending == null && !it.playing }
                        Playback.seek(initial.positionMs)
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
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
            }
        }
    }

    /** All three commands arrive before the previous fade can complete or B can confirm.
     * Both direct re-selection and an explicit reverse resume the original decoder.
     */
    @Test fun reselectDuringPauseFadeKeepsLatestIntent() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                try {
                    Playback.setOptions(preload = false, smooth = true)
                    Playback.playAt(initial.currentIndex)
                    await("verified playback") { it.playing && it.current == original }
                    Playback.seek(10_000)
                    val stable = await("past the fade-in") { it.playing && it.positionMs in 10_500L..20_000L }
                    Playback.toggle()
                    assertFalse(Playback.state.value.playWhenReady)
                    assertTrue("a smooth pause should still be fading", Playback.state.value.playing)
                    Playback.playAt(initial.queue.indexOf(other))
                    assertEquals(other, Playback.state.value.pending)
                    Playback.playAt(initial.currentIndex)
                    assertNull(Playback.state.value.pending)
                    val stopped = withTimeoutOrNull(600) {
                        Playback.state.first {
                            !it.playing || !it.playWhenReady || it.playbackTurn != stable.playbackTurn ||
                                it.pending != null || it.current != original || it.failed != null
                        }
                    }
                    if (stopped != null) fail("A stale fade stopped the reselected row: playing=${stopped.playing}, " +
                        "requested=${stopped.playWhenReady}, sameTurn=${stopped.playbackTurn == stable.playbackTurn}")
                    await("old decoder still advancing") { it.playing && it.positionMs >= stable.positionMs + 500 }

                    Playback.toggle()
                    Playback.next()
                    assertEquals(other, Playback.state.value.pending)
                    Playback.previous()
                    assertNull(Playback.state.value.pending)
                    val resumed = await("reverse resumes same turn") { it.playing && it.playWhenReady }
                    assertEquals(stable.playbackTurn, resumed.playbackTurn)
                    assertEquals(original, resumed.current)
                    Playback.toggle()
                    val paused = await("later pause wins") { !it.playing && !it.playWhenReady }
                    assertEquals(stable.playbackTurn, paused.playbackTurn)
                    assertEquals(original, paused.current)
                    assertNull(withTimeoutOrNull(400) {
                        Playback.state.first { it.playing || it.playWhenReady || it.pending != null || it.current != original }
                    })
                } finally {
                    try {
                        if (Playback.state.value.current != original || Playback.state.value.pending != null) {
                            Playback.playAt(initial.currentIndex)
                        }
                        if (Playback.state.value.playWhenReady) Playback.toggle()
                        await("restore paused row") { it.current == original && it.pending == null && !it.playing }
                        Playback.seek(initial.positionMs)
                    } finally {
                        Playback.exitPlayback()
                        Catalog.applyPlaybackOptions()
                        delay(400)
                    }
                }
                assertEquals(initial.queue, Playback.state.value.queue)
                assertEquals(initial.currentIndex, Playback.state.value.currentIndex)
                assertEquals(initial.positionMs, Playback.state.value.positionMs)
            }
        }
    }

    /** Complete an automatic A → B, then cancel a requested duplicate A while B fades out.
     * The first two fixture rows remain in their original order throughout the exercise.
     */
    @Test fun removingThePendingRowAfterAutomaticHandoffKeepsThePause() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val extra = initial.queue + initial.queue.first()
                try {
                    Playback.setOptions(preload = true, smooth = true, saveBattery = false, gapless = false)
                    Playback.playAll(extra, 0)
                    await("verified playback") { it.queue == extra && it.playing && it.currentIndex == 0 }
                    Playback.seek(86_500)
                    val switched = await("automatic handoff") {
                        it.currentIndex == 1 && it.change == TrackChange.AUTO && it.playing &&
                            it.pending == null && it.positionMs >= 100L
                    }
                    Playback.toggle()
                    Playback.playAt(extra.lastIndex)
                    assertEquals(extra.last(), Playback.state.value.pending)
                    Playback.remove(extra.lastIndex)
                    val retained = Playback.state.value
                    assertEquals(initial.queue, retained.queue)
                    assertNull(retained.pending)
                    assertFalse("a cancelled selection cannot revive a pause", retained.playWhenReady)
                    val paused = await("finish pause") { !it.playing && !it.playWhenReady }
                    assertEquals(switched.playbackTurn, paused.playbackTurn)
                    assertEquals(1, paused.currentIndex)
                    assertNull(withTimeoutOrNull(850) {
                        Playback.state.first {
                            it.playing || it.playWhenReady || it.pending != null || it.playbackTurn != paused.playbackTurn
                        }
                    })
                    Playback.toggle()
                    await("one tap resumes the retained row") {
                        it.playbackTurn == paused.playbackTurn && it.playing && it.positionMs > paused.positionMs
                    }
                } finally {
                    try {
                        if (Playback.state.value.queue == extra) Playback.remove(extra.lastIndex)
                        if (Playback.state.value.currentIndex != initial.currentIndex || Playback.state.value.pending != null) {
                            Playback.playAt(initial.currentIndex)
                        }
                        if (Playback.state.value.playWhenReady) Playback.toggle()
                        await("restore paused row") {
                            it.currentIndex == initial.currentIndex && it.pending == null && !it.playing
                        }
                        Playback.seek(initial.positionMs)
                    } finally {
                        Playback.exitPlayback()
                        Catalog.applyPlaybackOptions()
                        delay(400)
                    }
                }
                assertEquals(initial.queue, Playback.state.value.queue)
                assertEquals(initial.currentIndex, Playback.state.value.currentIndex)
                assertEquals(initial.positionMs, Playback.state.value.positionMs)
            }
        }
    }

    /** Exercise the real target handoff with verified local silence. Never write preferences
     * or request an online grant. Capture the decision that would trigger an online reload.
     */
    @Test fun lateQualityWriteCannotReloadAnotherPausedSong() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                val savedQuality = Playback.quality.value
                val gate = CompletableDeferred<Unit>()
                val reloads = mutableListOf<Boolean>()
                val changes = QualitySwitch({ Playback.qualityTarget() }, { _, _ ->
                    gate.await()
                    true
                }) { reloads.add(it) }
                try {
                    Playback.playAt(initial.currentIndex)
                    await("verified playback") { it.playing && it.current == original }
                    Playback.toggle()
                    await("pause") { !it.playing && !it.playWhenReady }
                    Playback.seek(12_000)
                    val shown = await("paused seek") { it.positionMs == 12_000L && !it.playing }
                    val first = checkNotNull(Playback.qualityTarget(shown))
                    val saving = async(start = CoroutineStart.UNDISPATCHED) { changes.choose("flac", first) }
                    Playback.next()
                    assertNull(Playback.qualityTarget(shown))
                    val pending = checkNotNull(Playback.qualityTarget())
                    assertNotSame(first, pending)
                    assertTrue(Playback.state.value.playWhenReady)
                    Playback.toggle()
                    val second = await("paused switch") {
                        it.current == other && !it.playing && !it.playWhenReady && it.pending == null
                    }
                    assertSame(pending, Playback.qualityTarget(second))
                    gate.complete(Unit)
                    assertTrue(saving.await())
                    assertEquals(listOf(false), reloads)
                    // A preference chosen for the pending row may still apply after it commits.
                    Playback.seek(8_000)
                    assertTrue(changes.choose("320", pending))
                    assertEquals(listOf(false, true), reloads)
                    assertEquals(8_000L, Playback.state.value.positionMs)
                    Playback.previous()
                    Playback.toggle()
                    val back = await("back to original") {
                        it.current == original && it.pending == null && !it.playing && !it.playWhenReady
                    }
                    assertNotSame(first, checkNotNull(Playback.qualityTarget(back)))
                    assertTrue(changes.choose("high", first))
                    assertEquals(listOf(false, true, false), reloads)
                    assertEquals(savedQuality, Playback.quality.value)
                } finally {
                    gate.cancel()
                    try {
                        if (Playback.state.value.current != original || Playback.state.value.pending != null) {
                            Playback.playAt(initial.currentIndex)
                        }
                        if (Playback.state.value.playWhenReady) Playback.toggle()
                        await("restore paused row") { it.current == original && it.pending == null && !it.playing }
                        Playback.seek(initial.positionMs)
                    } finally {
                        Playback.exitPlayback()
                        delay(400)
                    }
                }
                assertNull(Playback.qualityTarget())
                assertEquals(initial.queue, Playback.state.value.queue)
                assertEquals(initial.currentIndex, Playback.state.value.currentIndex)
                assertEquals(initial.positionMs, Playback.state.value.positionMs)
            }
        }
    }

    /** The last deck is retained for seeking after automatic navigation fails. An ended
     * ExoPlayer must lose its play flag too, even though a retry still has the original intent.
     */
    @Test fun failedContinuationRemainsPausedAfterSeek() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                // No such document provider. Unlike a missing MediaStore row, an unknown
                // provider stops navigation without skipping to the other valid fixture.
                val missing = "content://cn.flc.betterkugou.test.missing/document/unavailable"
                val bad = Track("local:$missing", "Unavailable provider", uri = missing)
                check(Catalog.db.currentLocalUri(bad) == null)
                try {
                    Playback.setOptions(preload = false, smooth = false)
                    Playback.playAt(initial.currentIndex)
                    await("verified playback") { it.playing && it.current == original }
                    Playback.enqueueNext(bad)
                    await("unavailable successor") { it.upcoming == listOf(bad) }
                    Playback.seek(88_500)
                    val stopped = await("failed automatic navigation") {
                        it.current == original && it.failed == bad && it.pending == null &&
                            !it.playing && !it.playWhenReady && it.positionMs >= 89_900
                    }
                    assertEquals(listOf(bad), stopped.upcoming)
                    Playback.retry()
                    assertEquals(bad, Playback.state.value.pending)
                    assertTrue(Playback.state.value.playWhenReady)
                    val retained = await("failed retry") {
                        it.current == original && it.failed == bad && !it.playing && !it.playWhenReady
                    }
                    Playback.seekFrom(SeekTarget(retained.playbackTurn, retained.currentIndex), 5_000)
                    await("seek accepted") { it.seekRevision > retained.seekRevision && it.positionMs == 5_000L }
                    val unexpected = withTimeoutOrNull(800) {
                        Playback.state.first {
                            it.playing || it.playWhenReady || it.positionMs != 5_000L ||
                                it.current != original || it.failed != bad || it.pending != null
                        }
                    }
                    if (unexpected != null) fail("Seek after failure changed paused state: " +
                        "playing=${unexpected.playing}, ready=${unexpected.playWhenReady}, " +
                        "position=${unexpected.positionMs}, failed=${unexpected.failed != null}, " +
                        "pending=${unexpected.pending != null}, same=${unexpected.current == original}")
                    Playback.toggle()
                    await("explicit resume") { it.playing && it.current == original && it.positionMs > 5_000L }
                } finally {
                    try {
                        if (Playback.state.value.playWhenReady) Playback.toggle()
                        val row = Playback.state.value.queue.indexOf(bad)
                        if (row >= 0) Playback.remove(row)
                        if (Playback.state.value.current == original) Playback.seek(initial.positionMs)
                    } finally {
                        Playback.exitPlayback()
                        Catalog.applyPlaybackOptions()
                        delay(400)
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertTrue(restored.upcoming.isEmpty())
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
            }
        }
    }

    @Test fun actualServiceMovesOnceAndNeverStartsARejectedRecording() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var browser: BrowseModel
            scenario.onActivity { browser = ViewModelProvider(it)[BrowseModel::class.java] }
            runBlocking(Dispatchers.Main) {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                val missing = "content://media/external/audio/media/9223372036854775806"
                val bad = Track("local:$missing", "Missing fixture", uri = missing)
                try {
                    Playback.setOptions(preload = true, smooth = true, gapless = true, restartOnPreviousNearEnd = true)
                    // A dated snapshot stays local. Feed the model only the two verified WAVs
                    // and a locked row, then start from the second playable row in reverse order.
                    check(Catalog.prefs.getBoolean("enqueueFullPlaylist", true))
                    val day = Sheet(Kind.DAILY, CollectionInfo("2000-01-01", "测试快照", ""))
                    browser.open(day)
                    withTimeout(5000) { while (browser.isRefreshingSheet) delay(20) }
                    val locked = Track("restricted:test:1", "不可用")
                    val reversed = initial.queue.reversed()
                    val shown = listOf(locked) + reversed
                    browser.detail = Results(shown, total = shown.size, fromSnapshot = true)
                    browser.playFromCollection(day.key, shown, reversed.last())
                    await("selected occurrence") { it.playing && it.queue == reversed && it.currentIndex == 1 }
                    browser.detail = Results(initial.queue, total = 2, fromSnapshot = true)
                    browser.playFromCollection(day.key, initial.queue, original)
                    await("play") { it.playing && it.current == original && it.queue == initial.queue && it.pending == null }
                    browser.closeSheet()
                    Playback.seek(85_000)
                    await("tail") { it.playing && it.positionMs >= 85_000 }
                    delay(400)
                    Playback.previous()
                    await("restart at tail") { it.playing && it.current == original && it.positionMs < 1500 }
                    assertEquals(initial.queue, Playback.state.value.queue)
                    Playback.toggle()
                    await("pause in place") { !it.playing && !it.playWhenReady }
                    Playback.seek(12_000)
                    await("paused mid-song") { !it.playing && it.positionMs == 12_000L }
                    // Deliver both commands in one main-loop turn, before the candidate can commit.
                    Playback.next()
                    assertEquals(other, Playback.state.value.pending)
                    Playback.enqueueNext(other)
                    Playback.previous()
                    assertNull(Playback.state.value.pending)
                    await("reverse kept the paused position") {
                        it.current == original && it.playing && it.playWhenReady && it.positionMs in 12_000L..14_000L
                    }
                    Playback.toggle()
                    await("pause after reverse") { !it.playing && !it.playWhenReady }
                    assertEquals(listOf(other), Playback.state.value.upcoming)
                    // Re-selecting the paused row resumes its own decoder. Only the active row's
                    // queued replay is fulfilled, even when it follows another priority entry.
                    Playback.enqueueNext(original)
                    assertEquals(listOf(other, original), Playback.state.value.upcoming)
                    Playback.play(original.copy())
                    assertNull(Playback.state.value.pending)
                    await("resume active row") { it.playing && it.current == original && it.positionMs >= 12_000 }
                    assertEquals(listOf(other), Playback.state.value.upcoming)
                    // The queued successor has been requested but cannot commit in this main-loop turn.
                    Playback.next()
                    assertEquals(other, Playback.state.value.pending)
                    Playback.playAt(initial.currentIndex)
                    assertNull(Playback.state.value.pending)
                    Playback.toggle()
                    await("pause after re-selection") { !it.playing && !it.playWhenReady }
                    assertNull(withTimeoutOrNull(400) {
                        Playback.state.first {
                            it.current != original || it.positionMs < 12_000L || it.playing || it.playWhenReady ||
                                it.pending != null || it.failed != null || it.upcoming != listOf(other)
                        }
                    })
                    Playback.cancelNext(other)
                    Playback.seek(84_000)
                    await("paused tail") { !it.playing && it.positionMs >= 84_000 }
                    delay(400)
                    Playback.previous()
                    await("restart from pause") {
                        it.playing && it.playWhenReady && it.current == original && it.positionMs < 1500
                    }
                    Playback.toggle()
                    await("pause after restart") { !it.playWhenReady && !it.playing }
                    Playback.previous()
                    await("previous from pause") { it.playing && it.playWhenReady && it.current == other && it.pending == null }
                    Playback.toggle()
                    await("pause before next") { !it.playWhenReady && !it.playing }
                    Playback.next()
                    await("next from pause") { it.playing && it.playWhenReady && it.current == original && it.pending == null }
                    Playback.seek(85_000)
                    delay(650)
                    // A preview must be retractable. Seeking back must not trigger a stale transition.
                    Playback.seek(5_000)
                    await("retracted") { it.playing && it.current == original && it.positionMs in 5000..6999 }
                    Playback.seek(87_300)
                    await("natural handoff") { it.current == other && it.playing }
                    assertTrue(Playback.state.value.positionMs < 1500)
                    assertEquals(TrackChange.AUTO, Playback.state.value.change)
                    Playback.enqueueNext(bad)
                    await("insert") { it.upcoming.singleOrNull() == bad }
                    Playback.seek(87_300)
                    await("bad successor skipped") { it.current == original && it.playing && it.upcoming.isEmpty() }
                    assertNull(Playback.state.value.failed)
                    assertTrue(Playback.state.value.queue.contains(bad))
                    Playback.play(bad)
                    await("explicit bad choice") { it.failed == bad && it.current == original }
                    Playback.toggle()
                    await("pause") { !it.playing && !it.playWhenReady }
                    Playback.remove(Playback.state.value.queue.indexOf(bad))
                    await("clean queue") { it.queue == initial.queue && it.failed == null }
                    assertEquals(original, Playback.state.value.current)
                    Playback.seek(initial.positionMs)
                    delay(350)
                    assertFalse(Playback.state.value.playing)
                } finally {
                    browser.closeSheet()
                    Playback.state.value.upcoming.forEach { Playback.cancelNext(it) }
                    val row = Playback.state.value.queue.indexOf(bad)
                    if (row >= 0) Playback.remove(row)
                    Playback.exitPlayback()
                    Catalog.applyPlaybackOptions()
                    delay(400)
                }
            }
        }
    }
}
