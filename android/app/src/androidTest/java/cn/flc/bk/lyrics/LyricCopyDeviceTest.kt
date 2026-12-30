package cn.flc.bk.lyrics

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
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
import cn.flc.bk.player.Playback
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real popup and gesture dispatch, but only a synthetic display and an in-memory writer. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LyricCopyDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.matches(text: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    private fun popup(label: String) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
        .firstOrNull { it.matches(label) }?.config?.getOrNull(SemanticsActions.OnClick)?.action

    @Test fun longPressSecondaryAndAccessibilityCopyOnlyVerifiedDisplayedRows() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val rows = List(96) { LyricLine(it * 2000L, "色卡 $it", translation = "card $it", reading = "注 $it") }
        val timeline = LyricTimeline(rows)
        var host: View? = null
        var version by mutableStateOf("first")
        var translated by mutableStateOf(true)
        var preview by mutableStateOf(false)
        var turn by mutableIntStateOf(1)
        val results = mutableListOf<String>()
        var seeks = 0
        var covers = 0
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                val data = LoadedLyrics(timeline, version, LyricSettings(translation = translated, reading = true))
                // Like the player, attach actions to the confirmed occurrence. A saved queue
                // can finish restoring after Activity creation on a cold tablet.
                if (Playback.restoredScope.collectAsState().value == null) return@setContent
                val confirmed = Playback.state.collectAsState().value.playbackTurn
                val seek = remember(turn, confirmed) { { _: Long -> seeks++; Unit } }
                MaterialTheme {
                    CompositionLocalProvider(LocalLyricClipboard provides { text: String -> results.add(text); Unit }) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LyricPage(Modifier.size(286.dp, 344.dp), seek, { covers++ }) {
                                TimedLyrics(data, 20_000, seek, Modifier.fillMaxSize(), reduceMotion = true,
                                    previewing = preview, onInteraction = {})
                            }
                        }
                    }
                }
            }
        }
        fun line() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree()
            ?.firstOrNull { it.matches("色卡 10") }
        fun reader() = line()?.config?.getOrNull(SemanticsActions.OnLongClick)?.action
        fun press(start: Long, down: Boolean, mouse: Boolean) {
            val view = checkNotNull(host)
            val point = checkNotNull(line()).boundsInRoot.center
            val prop = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = if (mouse) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
            }
            val coords = MotionEvent.PointerCoords().apply {
                x = point.x; y = point.y; size = 1f; pressure = if (down) 1f else 0f
            }
            val action = if (down) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_UP
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 1, arrayOf(prop), arrayOf(coords),
                0, if (mouse && down) MotionEvent.BUTTON_SECONDARY else 0, 1f, 1f, 0, 0,
                if (mouse) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(hint: String, check: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 5_000
                    do {
                        var done = false
                        scenario.onActivity { done = check() }
                        if (done) return
                        SystemClock.sleep(20)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail(hint)
                }
                fun focused() = host?.hasWindowFocus() == true && reader() != null
                await("Initial row") { focused() }
                val start = SystemClock.uptimeMillis()
                scenario.onActivity { press(start, true, false) }
                await("Long press") { popup("复制本句及翻译") != null }
                scenario.onActivity {
                    press(start, false, false)
                    assertTrue((host as RootForTest).semanticsOwner.rootSemanticsNode.tree()
                        .none { it.matches("回到当前句") })
                    assertTrue(results.isEmpty())
                    assertTrue(popup("复制本句及翻译")!!())
                }
                await("Return to list") { focused() }
                scenario.onActivity {
                    assertEquals(listOf("色卡 10\ncard 10"), results)
                    val now = SystemClock.uptimeMillis()
                    press(now, true, true)
                    press(now, false, true)
                }
                await("Right click") { popup("复制全部歌词") != null }
                scenario.onActivity { assertTrue(popup("复制全部歌词")!!()) }
                await("After copy all") { focused() }
                scenario.onActivity {
                    assertEquals(rows.joinToString("\n") { it.text }, results.last())
                    translated = false
                }
                await("Translation hidden") { focused() && !line()!!.matches("card 10") }
                lateinit var oldRow: () -> Boolean
                lateinit var oldItem: () -> Boolean
                scenario.onActivity {
                    oldRow = checkNotNull(reader())
                    assertTrue(oldRow())
                }
                await("Accessibility menu") { popup("复制本句") != null }
                scenario.onActivity {
                    assertNotNull(popup("复制本句及翻译"))
                    oldItem = checkNotNull(popup("复制本句"))
                    version = "second"
                }
                await("Version changed") { focused() && popup("复制本句") == null }
                scenario.onActivity {
                    oldItem()
                    assertFalse(oldRow())
                    assertTrue(reader()!!())
                }
                await("Second version") { popup("复制本句") != null }
                scenario.onActivity { turn++ }
                await("Same recording replayed") { focused() }
                scenario.onActivity {
                    assertEquals(2, results.size)
                    assertTrue(reader()!!())
                }
                await("Replay menu") { popup("复制本句") != null }
                scenario.onActivity { assertTrue(popup("复制本句")!!()); preview = true }
                await("Scrub disables copying") { line() != null && reader() == null }
                scenario.onActivity {
                    assertEquals(3, results.size)
                    assertEquals("色卡 10", results.last())
                    assertEquals(0, seeks)
                    assertEquals(0, covers)
                }
            }
        } finally { monitor.removeLifecycleCallback(callback) }
    }
}
