package cn.flc.bk.lyrics

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.player.LocalPlayerLyricTools
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.PlayerHeaderTools
import cn.flc.bk.player.PlayerLyricTools
import cn.flc.bk.player.PlayerMenu
import cn.flc.bk.player.PlayerMenuTarget
import cn.flc.bk.player.Track
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only synthetic rows and a separate preferences file. No player, lyric provider or media picker. */
@RunWith(AndroidJUnit4::class)
class LyricTimingDeviceTest {
    @Test @SdkSuppress(minSdkVersion = 29)
    fun liveCalibrationIsCancelableAndAReplacementVersionCannotInheritTheDraft() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val file = "lyric-preview-test-" + UUID.randomUUID()
        val prefs = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val first = lyricOffsetKey("test:record", "copy:a")
        val second = lyricOffsetKey("test:record", "copy:b")
        val original = LyricTimeline(listOf(LyricLine(0, "圆形"), LyricLine(2000, "三角形"),
            LyricLine(4000, "方形 · damn", translation = "滚蛋")))
        val releaseMask = CompletableDeferred<Unit>()
        var clears = 0
        var page by mutableStateOf<LoadedLyrics?>(null)
        var version by mutableStateOf(first)
        var cover by mutableStateOf(true)
        var reduced by mutableStateOf(true)
        var position by mutableStateOf(1950L)
        var hold = false
        val jumps = mutableListOf<Long>()
        val playback = PlaybackState(listOf(Track("sample", "试验台")), 0, playbackTurn = 7L)
        val menu = PlayerMenu(PlayerMenuTarget(playback), true, null, { playback },
            { fail("Cycle") }, { fail("Mode") }, null)
        val tools = PlayerLyricTools(menu::current)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                val sandbox = object : ContextWrapper(activity) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String, mode: Int) =
                        if (name == "lyrics") prefs else super.getSharedPreferences(name, mode)
                }
                activity.setContent {
                    val key = version
                    LaunchedEffect(key) {
                        val document = LyricDocument(key, original)
                        LyricSettingsRevision.collectLatest { revision ->
                            page = document.view(sandbox, revision, page?.settings?.showProfanity == true) { blank ->
                                clears++
                                page = blank
                                releaseMask.await()
                            }
                        }
                    }
                    val loaded = page ?: return@setContent
                    CompositionLocalProvider(LocalContext provides sandbox, LocalPlayerLyricTools provides tools) {
                        MaterialTheme {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.End) {
                                    PlayerHeaderTools(menu, true, { fail("Opened controls") },
                                        null, null, tools, cover, { cover = false }, { fail("Opened picker") })
                                    val area = Modifier.size(284.dp, 300.dp)
                                    if (cover) Box(area) else TimedLyrics(loaded, position,
                                        { jumps.add(it) }, area, reduceMotion = reduced, previewing = false,
                                        onInteraction = { hold = it })
                                }
                            }
                        }
                    }
                }
            }
        }
        fun find(node: SemanticsNode, text: String): SemanticsNode? {
            val config = node.config
            if (config.getOrNull(SemanticsProperties.ContentDescription) == listOf(text) ||
                config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
            return node.children.firstNotNullOfOrNull { find(it, text) }
        }
        fun control(text: String): SemanticsNode? {
            // A Compose dialog has its own window and semantics tree.
            val window = WindowInspector.getGlobalWindowViews().firstOrNull { it.isShown && it.hasWindowFocus() }
                ?: return null
            for (root in window.allViews.filterIsInstance<RootForTest>()) {
                find(root.semanticsOwner.rootSemanticsNode, text)?.let { return it }
            }
            return null
        }
        fun click(text: String, count: Int = 1) {
            val node = checkNotNull(control(text)) { "No action: $text" }
            val action = checkNotNull(node.config[SemanticsActions.OnClick].action)
            repeat(count) { assertTrue(action()) }
        }
        // A preceding keyboard test can focus a lyric on the returning pane and hold follow.
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            check(prefs.edit().putInt(second, -100).putInt("size", 18).commit())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(text: String, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var ok = false
                        scenario.onActivity { ok = condition() }
                        if (ok) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(text)
                }
                fun shown(text: String) = await("Missing $text") { control(text) != null }
                fun ready() = control("播放设置")?.let { !it.config.contains(SemanticsProperties.Disabled) } == true &&
                    (cover || tools.pane?.open != null)
                fun open(label: String) {
                    await("No available editor for $label") { ready() }
                    scenario.onActivity {
                        for (moved in listOf("歌词版本", "校准", "歌词设置")) assertNull(control(moved))
                        click("播放设置")
                    }
                    await("Unavailable menu entry $label") {
                        control(label)?.let { !it.config.contains(SemanticsProperties.Disabled) } == true
                    }
                    scenario.onActivity { click(label) }
                }
                open("歌词设置")
                shown("轮盘模式")
                scenario.onActivity {
                    assertFalse("The gear must reveal the lyric pane from the cover", cover)
                    position = 4100
                }
                shown("方形 · ****")
                scenario.onActivity { click("显示脏词") }
                shown("方形 · damn")
                scenario.onActivity {
                    assertFalse(prefs.contains("showProfanity"))
                    position = 1950
                }
                scenario.onActivity { click("轮盘模式") }
                shown("已减少动态，播放时按直列显示。轮盘设置会保留。")
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    // The dialog has focus, while the underlying player window does not.
                    scenario.onActivity { reduced = false }
                    shown("小窗口会自动收窄弧度。")
                    scenario.onActivity { click("预览换句") }
                    shown("轮盘预览，当前句为三角尺")
                    scenario.onActivity { reduced = true }
                    shown("已减少动态，播放时按直列显示。轮盘设置会保留。")
                }
                scenario.onActivity { click("取消") }
                open("校准")
                shown("当前句 · 00:00.000")
                scenario.onActivity {
                    assertTrue(hold)
                    assertNull(control("显示脏词"))
                    assertNull(control("歌词分割"))
                    assertNotNull(control("圆形"))
                    click("提前 50 ms")
                }
                shown("当前句 · 00:01.950")
                scenario.onActivity {
                    assertNotNull(control("三角形"))
                    assertFalse(prefs.contains(first))
                    assertEquals("提前 50 ms", control("歌词偏移")!!.config[SemanticsProperties.StateDescription])
                    click("提前 50 ms", 11)
                }
                shown("本版歌词 · 提前 500 ms")
                scenario.onActivity {
                    assertNotNull(control("提前 50 ms")!!.config.getOrNull(SemanticsProperties.Disabled))
                    click("重置")
                }
                shown("本版歌词 · 同步 0 ms")
                scenario.onActivity { click("延后 50 ms") }
                shown("本版歌词 · 延后 50 ms")
                scenario.onActivity { position = 2050 }
                shown("当前句 · 00:02.050")
                scenario.onActivity { click("取消") }
                await("Cancel did not return to the live pane") { !hold && ready() }
                scenario.onActivity {
                    assertFalse(prefs.contains(first))
                }
                open("校准")
                shown("本版歌词 · 同步 0 ms")
                scenario.onActivity { click("提前 50 ms") }
                shown("本版歌词 · 提前 50 ms")
                scenario.onActivity { version = second }
                await("Draft survived a version change") { !hold && page?.offsetKey == second && ready() }
                scenario.onActivity {
                    assertFalse(prefs.contains(first))
                }
                open("校准")
                shown("本版歌词 · 延后 100 ms")
                // Simulate an independent appearance change after opening the calibration.
                check(prefs.edit().putInt("size", 26).commit())
                scenario.onActivity {
                    val slider = checkNotNull(control("歌词偏移"))
                    assertTrue(checkNotNull(slider.config[SemanticsActions.SetProgress].action).invoke(500f))
                }
                shown("本版歌词 · 提前 500 ms")
                scenario.onActivity { click("保存") }
                await("Offset was not saved") {
                    !hold && ready() && prefs.getInt(second, 0) == 500 && page?.settings?.offset == 500
                }
                assertEquals(mapOf(second to 500, "size" to 26), prefs.all)
                open("校准")
                shown("本版歌词 · 提前 500 ms")
                scenario.onActivity { click("重置") }
                shown("本版歌词 · 同步 0 ms")
                scenario.onActivity { click("保存") }
                await("Reset was not saved") { !hold && !prefs.contains(second) && page?.settings?.offset == 0 }
                assertEquals(mapOf("size" to 26), prefs.all)
                // Simulate an import while a playback editor has an unsaved adjustment.
                // The suspended converter makes the otherwise brief intermediate view observable.
                check(prefs.edit().putBoolean("showProfanity", true).commit())
                LyricSettingsRevision.update { it + 1 }
                // The reset dialog can still own focus after its preference write has finished.
                await("Unmasked version did not return to the player") {
                    page?.settings?.showProfanity == true && ready()
                }
                scenario.onActivity {
                    position = 4100
                }
                open("歌词设置")
                shown("显示脏词")
                shown("方形 · damn")
                scenario.onActivity { click("提前 50 ms") }
                shown("本版歌词 · 提前 50 ms")
                check(prefs.edit().putInt("spacing", 16).commit())
                LyricSettingsRevision.update { it + 1 }
                await("Ordinary settings caused an unnecessary clear") { page?.settings?.spacing == 16 }
                scenario.onActivity {
                    assertEquals(0, clears)
                    assertNotNull(control("方形 · damn"))
                }
                check(prefs.edit().putBoolean("showProfanity", false).commit())
                LyricSettingsRevision.update { it + 1 }
                shown("当前没有歌词")
                scenario.onActivity {
                    assertEquals(1, clears)
                    assertTrue(checkNotNull(page).timeline.lines.isEmpty())
                    assertNull(page?.display)
                    assertNull(control("方形 · damn"))
                    assertNotNull(control("本版歌词 · 提前 50 ms"))
                }
                releaseMask.complete(Unit)
                shown("方形 · ****")
                scenario.onActivity {
                    assertEquals("**", page?.timeline?.lines?.last()?.translation)
                    assertEquals("方形 · damn", original.lines.last().text)
                    assertNotNull(control("本版歌词 · 提前 50 ms"))
                    click("显示脏词")
                }
                shown("方形 · damn")
                scenario.onActivity { click("取消") }
                await("Cancel did not retain the imported policy") { !hold && ready() }
                assertFalse(prefs.getBoolean("showProfanity", true))
                assertFalse(prefs.contains(second))
                assertTrue(jumps.isEmpty())
            }
        } finally {
            releaseMask.complete(Unit)
            monitor.removeLifecycleCallback(callback)
            app.deleteSharedPreferences(file)
        }
    }
}
