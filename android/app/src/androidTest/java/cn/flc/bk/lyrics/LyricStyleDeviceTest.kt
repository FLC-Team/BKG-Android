package cn.flc.bk.lyrics

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.sp
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.importLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated settings file, no player, lyric provider, picker, account or overlay permission. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LyricStyleDeviceTest {
    @Test fun damagedWheelFieldsAreIsolatedAndCalibrationRollbackDoesNotRepairOrEraseOtherKeys() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "lyric-rollback-" + UUID.randomUUID()
        val saved = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val key = lyricOffsetKey("test", "calibration")
        val reject = AtomicBoolean(true)
        val sandbox = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "lyrics")
                return object : SharedPreferences by saved {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = saved.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun commit(): Boolean = editor.commit() && !reject.getAndSet(false)
                        }
                    }
                }
            }
        }
        try {
            check(saved.edit().putString("wheelArcDegrees", "54").putInt("wheelSpacingPercent", 119)
                .putString("wheelOpening", "up").putInt("wheelPace", 3).putBoolean("alignEnd", true)
                .putString("segmentLyrics", "true").putInt("showProfanity", 1)
                .putInt("size", 26).putInt(key, 250).commit())
            val raw = saved.all
            val initial = readLyricSettings(sandbox, key)
            assertEquals(LyricSettings(offset = 250, size = 26, fitLyricSize = false), initial)
            val draft = initial.copy(offset = 0, wheel = true)
            assertEquals(cn.flc.bk.RestoreResult.REVERTED, saveLyricDraft(sandbox, key, initial, draft, true))
            assertEquals(raw, saved.all)
            assertEquals(cn.flc.bk.RestoreResult.SAVED, saveLyricDraft(sandbox, key, initial, draft, true))
            assertEquals(raw - key, saved.all)
            assertEquals(if (android.os.Build.VERSION.SDK_INT >= 31) 25 else 0, initial.activeBlur)
            check(saved.edit().putInt("blur", 0).putInt("spacing", 8).commit())
            val previous = readLyricSettings(sandbox, key)
            assertEquals(0, previous.activeBlur)
            assertEquals(8, previous.spacing)
            assertEquals("simplified", previous.script)
            assertEquals("original", readLyricSettings(sandbox, key, fullScreen = false).script)
            val fitted = previous.copy(fitLyricSize = true, spacing = 0, size = 64,
                blurEnabled = false, blurPercent = 93)
            assertEquals(cn.flc.bk.RestoreResult.SAVED, saveLyricDraft(sandbox, key, previous, fitted, false))
            assertEquals(fitted, readLyricSettings(sandbox, key))
            assertFalse(saved.contains("script"))
            val changed = fitted.copy(script = "traditional", blurEnabled = true)
            assertEquals(cn.flc.bk.RestoreResult.SAVED, saveLyricDraft(sandbox, key, fitted, changed, false))
            assertEquals(changed, readLyricSettings(sandbox, key, fullScreen = false))
        } finally {
            app.deleteSharedPreferences(file)
        }
    }

    private fun SemanticsNode.find(text: String): SemanticsNode? {
        if (config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription) == listOf(text)) return this
        return children.firstNotNullOfOrNull { it.find(text) }
    }
    private fun control(text: String): SemanticsNode? {
        val root = WindowInspector.getGlobalWindowViews().firstOrNull { it.hasWindowFocus() && it.isShown }
        return root?.allViews?.filterIsInstance<RootForTest>()?.firstNotNullOfOrNull {
            it.semanticsOwner.rootSemanticsNode.find(text)
        }
    }
    private fun press(text: String) {
        val node = checkNotNull(control(text)) { text }
        assertTrue(node.config[SemanticsActions.OnClick].action?.invoke() == true)
    }
    private fun sampleSize() = mutableListOf<TextLayoutResult>().also { layout ->
        val sample = checkNotNull(control("云边的书签"))
        assertTrue(sample.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layout) == true)
    }.single().layoutInput.style.fontSize

    @Test fun editWithoutTrackCancelAndRetryPreserveVersionTimingAndOverlayChoices() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val file = "style-test-${UUID.randomUUID()}"
        val saved = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val reject = AtomicBoolean(false)
        val privateKey = lyricOffsetKey("fixture", "private-version")
        val isolated = object : SharedPreferences by saved {
            override fun getInt(key: String?, defValue: Int): Int {
                check(key != null && !key.startsWith("offset.")) { "Style read a timing key" }
                return saved.getInt(key, defValue)
            }
            override fun edit(): SharedPreferences.Editor {
                val edit = saved.edit()
                return object : SharedPreferences.Editor by edit {
                    override fun commit(): Boolean = edit.commit() && !reject.getAndSet(false)
                }
            }
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                val sandbox = object : ContextWrapper(activity) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String, mode: Int) =
                        if (name == "lyrics") isolated else super.getSharedPreferences(name, mode)
                }
                activity.setContent {
                    CompositionLocalProvider(LocalContext provides sandbox) {
                        MaterialTheme { Column { LyricStyleButton() } }
                    }
                }
            }
        }
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            check(saved.edit().putInt(privateKey, 250).putInt("size", 20).putInt("floatingSize", 30)
                .putString("floatingSecond", "next").commit())
            val before = saved.all
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(text: String, ready: () -> Boolean = { true }) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var found = false
                        scenario.onActivity { found = control(text) != null && ready() }
                        if (found) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("Missing $text")
                }
                fun setSize(value: Float) {
                    val slider = checkNotNull(control("字号"))
                    assertTrue(slider.config[SemanticsActions.SetProgress].action?.invoke(value) == true)
                }
                fun checked(label: String) =
                    checkNotNull(control(label)).config[SemanticsProperties.ToggleableState] == ToggleableState.On
                await("通用歌词样式")
                scenario.onActivity { press("通用歌词样式") }
                await("云边的书签")
                scenario.onActivity {
                    // The UI stores the base size. Its current line is 1.125 times larger.
                    assertEquals(22.5f.sp, sampleSize())
                    assertNull(control("歌词偏移"))
                    assertNotNull(control("A bookmark in the clouds"))
                    setSize(30f)
                }
                await("字号  30 sp") { sampleSize() == 33.75f.sp }
                await("北京大学图书馆 · ****")
                scenario.onActivity {
                    assertFalse(checked("显示脏词"))
                    assertFalse(checked("歌词分割"))
                    press("显示脏词")
                }
                await("北京大学图书馆 · damn")
                scenario.onActivity { press("歌词分割") }
                await("歌词分割") { checked("歌词分割") && checked("显示脏词") }
                scenario.onActivity { press("取消") }
                await("通用歌词样式") { control("保存") == null }
                assertEquals(before, saved.all)
                scenario.onActivity { press("通用歌词样式") }
                await("字号  20 sp")
                scenario.onActivity { press("显示音译") }
                await("yún biān de shū qiān")
                scenario.onActivity { press("显示翻译") }
                await("云边的书签") { control("A bookmark in the clouds") == null }
                scenario.onActivity { setSize(28f) }
                await("字号  28 sp") { sampleSize() == 31.5f.sp }
                scenario.onActivity { press("显示脏词") }
                await("北京大学图书馆 · damn")
                reject.set(true)
                scenario.onActivity { press("保存") }
                await("保存失败，重试")
                assertEquals(20, saved.getInt("size", -1))
                assertFalse(saved.getBoolean("reading", false))
                assertFalse(saved.getBoolean("showProfanity", false))
                scenario.onActivity {
                    assertEquals(31.5f.sp, sampleSize())
                    assertTrue(checked("显示脏词"))
                    press("保存失败，重试")
                }
                await("通用歌词样式") { control("云边的书签") == null }
                assertEquals(28, saved.getInt("size", -1))
                assertTrue(saved.getBoolean("reading", false))
                assertTrue(saved.getBoolean("showProfanity", false))
                assertFalse(saved.getBoolean("translation", true))
                assertEquals(250, saved.getInt(privateKey, -1))
                assertEquals(1, saved.all.keys.count { it.startsWith("offset.") })
                assertEquals(30, saved.getInt("floatingSize", -1))
                assertEquals("next", saved.getString("floatingSecond", null))
                scenario.onActivity { press("通用歌词样式") }
                await("云边的书签")
                scenario.onActivity { press("靠右") }
                scenario.onActivity { press("轮盘模式") }
                await("轮盘弧度")
                fun move(label: String, value: Float) {
                    scenario.onActivity {
                        assertTrue(checkNotNull(control(label)).config[SemanticsActions.SetProgress]
                            .action?.invoke(value) == true)
                    }
                }
                move("轮盘弧度", 108f)
                await("轮盘弧度  108°")
                move("轮盘间距", 145f)
                await("轮盘间距  145%")
                scenario.onActivity { press("向右") }
                await("向右") { control("向右")?.config?.getOrNull(SemanticsProperties.Selected) == true }
                scenario.onActivity { press("柔和") }
                await("柔和") { control("柔和")?.config?.getOrNull(SemanticsProperties.Selected) == true }
                scenario.onActivity { press("预览换句") }
                scenario.recreate()
                await("轮盘弧度  108°")
                await("轮盘间距  145%")
                assertFalse(saved.getBoolean("wheel", false))
                check(saved.edit().putInt("size", 22).putBoolean("segmentLyrics", true)
                    .putBoolean("showProfanity", false).commit())
                // Simulate an import holding the write lock while Android rebuilds the whole window.
                val owner = Any()
                runBlocking { importLock.lock(owner) }
                try {
                    scenario.onActivity { press("保存") }
                    await("保存") { control("保存")?.config?.contains(SemanticsProperties.Disabled) == true }
                    scenario.recreate()
                    await("保存") { control("保存")?.config?.contains(SemanticsProperties.Disabled) == true }
                } finally {
                    importLock.unlock(owner)
                }
                await("通用歌词样式") { control("云边的书签") == null }
                assertTrue(saved.getBoolean("wheel", false))
                assertTrue(saved.getBoolean("alignEnd", false))
                assertFalse(saved.getBoolean("centered", true))
                assertEquals(108, saved.getInt("wheelArcDegrees", -1))
                assertEquals(145, saved.getInt("wheelSpacingPercent", -1))
                assertEquals("right", saved.getString("wheelOpening", null))
                assertEquals("soft", saved.getString("wheelPace", null))
                assertEquals(22, saved.getInt("size", -1))
                assertTrue(saved.getBoolean("segmentLyrics", false))
                assertFalse(saved.getBoolean("showProfanity", true))
                assertEquals(250, saved.getInt(privateKey, -1))
                assertEquals(30, saved.getInt("floatingSize", -1))
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            app.deleteSharedPreferences(file)
        }
    }
}
