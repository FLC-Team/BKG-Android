package cn.flc.bk.player

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.provider.Settings
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Observe the real Media3 gain on verified silence. Device music volume and
 * mute state are read-only throughout, including test cleanup.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerVolumeDeviceTest {
    private suspend fun await(label: String, predicate: (PlaybackState) -> Boolean) =
        withTimeoutOrNull(8_000) { Playback.state.first(predicate) } ?: run {
            val state = Playback.state.value
            error("$label index=${state.currentIndex} playing=${state.playing} requested=${state.playWhenReady} " +
                "pending=${state.pending != null} failed=${state.failed != null}")
        }

    private fun deck(): ExoPlayer {
        val ref = Playback::class.java.getDeclaredField("ownerRef")
            .apply { isAccessible = true }.get(Playback) as WeakReference<*>
        val owner = ref.get() as PlaybackService
        check(Playback.isCurrent(owner))
        return PlaybackService::class.java.getDeclaredField("active")
            .apply { isAccessible = true }.get(owner) as ExoPlayer
    }

    /** A running fade can still be below its target when the new deck first
     * reports isPlaying. Wait for its actual endpoint, not a fixed frame count.
     */
    private suspend fun expectGain(player: ExoPlayer, expected: Float) {
        withTimeoutOrNull(3_000) {
            while (abs(player.volume - expected) > .0001f) delay(16)
        }
        assertSame(player, deck())
        assertTrue(player.isPlaying)
        assertEquals(expected, player.volume, .0001f)
    }

    @Test fun playerGainMuteAndCurveSurvivePauseAndDeckChangesWithoutChangingSystemVolume() {
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun offline() {
            check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
            check(network.activeNetwork == null)
        }
        offline()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = await("restore pair") { it.queue.size == 2 }
                SilentPair.verify(initial)
                val session = checkNotNull(Catalog.active.value)
                check(session.owner == "guest" && session.login == null && session.isCurrentSession())
                val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
                val systemVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val systemMuted = audio.isStreamMute(AudioManager.STREAM_MUSIC)
                fun systemUnchanged() {
                    assertEquals(systemVolume, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
                    assertEquals(systemMuted, audio.isStreamMute(AudioManager.STREAM_MUSIC))
                }
                val prefs = app.getSharedPreferences("player_volume", Context.MODE_PRIVATE)
                val keys = setOf("percent", "lastAudible", "muted")
                val saved = prefs.all.filterKeys { key -> key in keys }
                check(saved.all { (key, value) -> if (key == "muted") value is Boolean else value is Int })
                val original = Playback.volume.value
                val originalCurve = Playback.volumeCurveEnabled
                val other = initial.queue.single { song -> song != initial.current }
                // Independent reference point from MusicPlayer.js masterVolumeGain at 50%.
                val curved = .32287566f
                try {
                    Playback.setOptions(preload = false, smooth = true, skipTrailingSilence = false)
                    Playback.setVolumeCurve(false)
                    Playback.setVolume(50)
                    assertEquals(50, Playback.volume.value.percent)
                    assertFalse(Playback.volume.value.muted)
                    assertFalse(Playback.state.value.sessionActive || Playback.waitingForService())
                    Playback.playAll(initial.queue, initial.currentIndex)
                    val first = await("first playing deck") { it.current == initial.current && it.playing }
                    val player = deck()
                    expectGain(player, .5f)
                    Playback.setVolumeCurve(true)
                    expectGain(player, curved)
                    assertEquals(50, Playback.volume.value.percent)
                    Playback.toggleMute()
                    assertTrue(Playback.volume.value.muted)
                    assertEquals(50, Playback.volume.value.percent)
                    expectGain(player, 0f)
                    val mutedAt = player.currentPosition
                    val advancing = await("muted clock") { it.positionMs >= mutedAt + 350 }
                    assertEquals(first.playbackTurn, advancing.playbackTurn)
                    assertTrue(advancing.playing && advancing.playWhenReady)
                    systemUnchanged()

                    Playback.next()
                    val next = await("muted handoff") { it.current == other && it.playing && it.pending == null }
                    val second = deck()
                    assertNotSame(player, second)
                    expectGain(second, 0f)
                    await("muted fade completed") { it.current == other && it.positionMs >= 350 && it.playing }
                    expectGain(second, 0f)
                    Playback.toggleMute()
                    assertFalse(Playback.volume.value.muted)
                    expectGain(second, curved)
                    Playback.setVolume(0)
                    assertEquals(0, Playback.volume.value.percent)
                    assertTrue(Playback.volume.value.muted)
                    assertEquals(50, Playback.volume.value.lastAudible)
                    expectGain(second, 0f)
                    Playback.toggleMute()
                    assertEquals(50, Playback.volume.value.percent)
                    assertFalse(Playback.volume.value.muted)
                    expectGain(second, curved)
                    systemUnchanged()

                    Playback.toggle()
                    val paused = await("paused") { !it.playing && !it.playWhenReady }
                    assertEquals(next.playbackTurn, paused.playbackTurn)
                    Playback.setVolumeCurve(false)
                    Playback.toggleMute()
                    Playback.toggleMute()
                    assertNull("Volume changed transport while paused", withTimeoutOrNull(450) {
                        Playback.state.first { state ->
                            state.playing || state.playWhenReady || state.pending != null ||
                                state.playbackTurn != paused.playbackTurn || state.positionMs != paused.positionMs
                        }
                    })
                    Playback.toggle()
                    await("resume") { it.playing && it.current == other }
                    expectGain(second, .5f)
                    Playback.next()
                    await("audible handoff") { it.current == initial.current && it.playing && it.pending == null }
                    val third = deck()
                    assertNotSame(second, third)
                    expectGain(third, .5f)
                    Playback.setVolume(100)
                    expectGain(third, 1f)
                    systemUnchanged()
                    offline()
                } finally {
                    withContext(NonCancellable) {
                        try {
                            if (session.isCurrentSession()) {
                                Playback.playAll(initial.queue, initial.currentIndex)
                                await("restore playback") {
                                    it.queue == initial.queue && it.currentIndex == initial.currentIndex &&
                                        it.pending == null && it.upcoming.isEmpty() && it.playing
                                }
                                Playback.toggle()
                                await("restore pause") { !it.playing && !it.playWhenReady }
                                Playback.seek(initial.positionMs)
                                await("restore position") { it.positionMs == initial.positionMs }
                            }
                        } finally {
                            if (session.isCurrentSession()) Playback.exitPlayback()
                            Catalog.applyPlaybackOptions()
                            Playback.setVolumeCurve(originalCurve)
                            Playback.setVolume(original.lastAudible)
                            Playback.setVolume(original.percent)
                            if (Playback.volume.value.muted != original.muted) Playback.toggleMute()
                            // Restore missing keys as missing, even on a fresh guest installation.
                            val edit = prefs.edit()
                            keys.forEach { key ->
                                when (val value = saved[key]) {
                                    is Int -> edit.putInt(key, value)
                                    is Boolean -> edit.putBoolean(key, value)
                                    else -> edit.remove(key)
                                }
                            }
                            withContext(Dispatchers.IO) { check(edit.commit()) }
                        }
                    }
                }
                val restored = Playback.state.value
                assertEquals(initial.queue, restored.queue)
                assertEquals(initial.currentIndex, restored.currentIndex)
                assertEquals(initial.positionMs, restored.positionMs)
                assertEquals(initial.upcoming, restored.upcoming)
                assertEquals(initial.mode, restored.mode)
                assertFalse(restored.playWhenReady || restored.playing || restored.sessionActive)
                assertEquals(original, Playback.volume.value)
                assertEquals(originalCurve, Playback.volumeCurveEnabled)
                assertEquals(saved, prefs.all.filterKeys { key -> key in keys })
                systemUnchanged()
                offline()
            }
        }
    }
}
