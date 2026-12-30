package cn.flc.bk.player

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.ImportedPreferences
import cn.flc.bk.PreferenceFiles
import cn.flc.bk.PreferenceReview
import cn.flc.bk.StartupPage
import cn.flc.bk.saveReview
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android preference types, with neither the application's files nor the running player as a target. */
@RunWith(AndroidJUnit4::class)
class PlaybackOptionsDeviceTest {
    private val custom = PlaybackOptions(PreloadPolicy(false, false, false), smooth = false,
        gapless = true, restartOnPreviousNearEnd = true, quality = "high", skipTrailingSilence = false,
        volumeCurveEnabled = true)

    @Test fun anInvalidKeyCannotChangeOtherControlsOrBecomeAnImportBaseline() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val playerFile = "test-playback-$id"
        val lyricsFile = "test-style-$id"
        val prefs = app.getSharedPreferences(playerFile, Context.MODE_PRIVATE)
        val style = app.getSharedPreferences(lyricsFile, Context.MODE_PRIVATE)
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "lyrics" && mode == Context.MODE_PRIVATE)
                return style
            }
        }
        val files = PreferenceFiles(context, prefs) { StartupPage.HOME }
        try {
            assertEquals(PlaybackOptions(PreloadPolicy(), true, false, false, "128"), prefs.playbackOptions())
            assertTrue(prefs.playbackOptions().skipTrailingSilence)
            assertFalse(prefs.playbackOptions().volumeCurveEnabled)
            assertTrue(prefs.all.isEmpty())
            assertTrue(prefs.edit().putInt("volume", 37).putBoolean("muted", true).commit())
            val desired = files.read().copy(preload = false, unmeteredOnly = false, saveBattery = false,
                smooth = false, gapless = true, restartOnPreviousNearEnd = true, quality = "high",
                queueRestore = QueueRestore.NONE, skipTrailingSilence = false, volumeCurveEnabled = true)
            assertTrue(files.write(desired))
            assertEquals(desired, files.read())
            assertEquals(37, prefs.getInt("volume", -1))
            assertTrue(prefs.getBoolean("muted", false))
            withContext(Dispatchers.Main) {
                initializePlaybackOptions({
                    assertNotSame(Looper.getMainLooper(), Looper.myLooper())
                    prefs.playbackOptions()
                }) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    assertEquals(custom, it)
                    assertEquals(QueueRestore.NONE, prefs.queueRestore())
                }
            }
            val review = PreferenceReview(desired, ImportedPreferences(desired.copy(smooth = true)))
            val damaged = mapOf(
                "preload" to custom.copy(preload = custom.preload.copy(enabled = true)),
                "unmeteredOnly" to custom.copy(preload = custom.preload.copy(unmeteredOnly = true)),
                "saveBattery" to custom.copy(preload = custom.preload.copy(saveBattery = true)),
                "smooth" to custom.copy(smooth = true),
                "volumeCurveEnabled" to custom.copy(volumeCurveEnabled = false),
                "gapless" to custom.copy(gapless = false),
                "skipTrailingSilence" to custom.copy(skipTrailingSilence = true),
                "restartOnPreviousNearEnd" to custom.copy(restartOnPreviousNearEnd = false),
                "quality" to custom.copy(quality = "128"),
                QueueRestore.PREFERENCE to custom
            )
            for ((key, fallback) in damaged) {
                assertTrue(files.write(desired))
                assertTrue(prefs.edit().putInt(key, 1).commit())
                val before = prefs.all
                assertEquals(key, fallback, prefs.playbackOptions())
                assertEquals(if (key == QueueRestore.PREFERENCE) QueueRestore.FULL else QueueRestore.NONE,
                    prefs.queueRestore())
                val failure = runCatching {
                    saveReview(review, { files.read() }) { error("A damaged snapshot must not be written") }
                }.exceptionOrNull()
                assertTrue(key, failure is ClassCastException)
                assertEquals(before, prefs.all)
            }
            for (key in listOf("quality", QueueRestore.PREFERENCE)) {
                assertTrue(files.write(desired))
                assertTrue(prefs.edit().putString(key, "unknown").commit())
                assertEquals(if (key == "quality") custom.copy(quality = "128") else custom,
                    prefs.playbackOptions())
                assertTrue(runCatching { files.read() }.exceptionOrNull() is IllegalStateException)
                assertEquals("unknown", prefs.getString(key, null))
            }
        } finally {
            app.deleteSharedPreferences(playerFile)
            app.deleteSharedPreferences(lyricsFile)
        }
    }
}
