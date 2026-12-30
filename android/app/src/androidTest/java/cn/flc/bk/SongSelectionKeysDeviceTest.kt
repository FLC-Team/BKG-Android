package cn.flc.bk

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Use actual selectable rows and a compact toolbar. No URI, artwork, catalogue ID or playback. */
@RunWith(AndroidJUnit4::class)
class SongSelectionKeysDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun keyboardHoldToggleAndEscapeRespectRowFocusAndAnnounceTheCompactCount() {
        assumeTrue(runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }.login == null)
        val tracks = listOf(Track("sample-a", "样本甲"), Track("sample-b", "样本乙"))
        val input = SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        var host: View? = null
        lateinit var mode: InputModeManager
        var plays = 0
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val model = viewModel<BrowseModel>(key = "keyboard-selection")
                val browser = remember(model) { model.apply { viewModelScope.cancel() } }
                host = LocalView.current
                mode = LocalInputModeManager.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 260f, constraints.maxHeight / 340f)
                    CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                        MaterialTheme {
                            Box(Modifier.size(256.dp, 330.dp)) {
                                val selection = rememberSongSelection(input, tracks, tracks)
                                SongSelectionFrame(selection, false, false, false, { fail("Unexpected batch") }) {
                                    Column {
                                        tracks.forEach { song ->
                                            SongRow(song, browser, false, {}, selected = song.id in selection.ids,
                                                select = { selection.toggle(song.id) },
                                                selecting = selection.ids.isNotEmpty()) { plays++ }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun row(index: Int) = nodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == tracks[index].title } == true
        }
        fun SemanticsNode.focus() {
            assertTrue(config[SemanticsActions.RequestFocus].action!!.invoke())
        }
        fun key(up: Boolean = false, code: Int = KeyEvent.KEYCODE_SPACE, repeat: Int = 0) {
            val time = SystemClock.uptimeMillis()
            host!!.dispatchKeyEvent(KeyEvent(time, time, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN,
                code, repeat))
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(message: String, match: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var done = false
                        scenario.onActivity { done = match() }
                        if (done) return
                        SystemClock.sleep(20)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(message)
                }
                await("No selectable row") { host?.hasWindowFocus() == true && row(1) != null }
                scenario.onActivity { mode.requestInputMode(InputMode.Keyboard) }
                await("Keyboard focus unavailable") { mode.inputMode == InputMode.Keyboard }
                scenario.onActivity {
                    assertEquals("播放歌曲", row(0)!!.config[SemanticsActions.OnClick].label)
                    row(0)!!.focus()
                    key()
                    key(up = true)
                    key()
                    // Transfer focus into the nested 'more' button while a hold is pending.
                    nodes().first {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("更多操作") == true
                    }.focus()
                    key()
                }
                SystemClock.sleep(650)
                scenario.onActivity {
                    key(up = true)
                    assertTrue("Button stole selection", input.selected.value.isEmpty())
                    row(0)!!.focus()
                    key()
                }
                await("Hold did not select the focused row") {
                    input.selected.value == setOf("sample-a") &&
                        row(0)?.config?.getOrNull(SemanticsProperties.Selected) == true
                }
                scenario.onActivity {
                    key(repeat = 2)
                    key(up = true)
                    assertEquals(setOf("sample-a"), input.selected.value)
                    assertEquals("取消选中", row(0)!!.config[SemanticsActions.OnClick].label)
                    assertEquals("选中", row(1)!!.config[SemanticsActions.OnClick].label)
                    row(1)!!.focus()
                    key()
                    key(up = true)
                }
                await("Compact selection count was not announced") {
                    input.selected.value == setOf("sample-a", "sample-b") && nodes().any {
                        it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite &&
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("已选 2 首") == true
                    }
                }
                scenario.onActivity {
                    key(code = KeyEvent.KEYCODE_ESCAPE)
                    key(up = true, code = KeyEvent.KEYCODE_ESCAPE)
                    assertTrue(input.selected.value.isEmpty())
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { assertEquals(0, plays) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.setInTouchMode(true)
        }
    }
}
