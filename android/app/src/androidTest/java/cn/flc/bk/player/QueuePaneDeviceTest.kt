package cn.flc.bk.player

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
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
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real field, lazy list, keyboard dispatch and Back handlers with no audio,
 * playback service or remote metadata. Occurrences 3 and 902 deliberately share one object.
 */
@RunWith(AndroidJUnit4::class)
class QueuePaneDeviceTest {
    private fun SemanticsNode.nodes(): List<SemanticsNode> = listOf(this) + children.flatMap { it.nodes() }

    /** Cancel and reinsert between frames. Only the revision changes, even the two List
     * references are identical. Exercise both the visible popup and retained accessibility events.
     */
    @SdkSuppress(minSdkVersion = 29)
    @Test fun reinsertedPriorityRetiresRowMenuAndClearConfirmationEvenWithIdenticalLists() {
        val first = Track("fixture:first", "当前项")
        val second = Track("fixture:second", "插播项")
        var state by mutableStateOf(PlaybackState(listOf(first, second), 0, upcoming = listOf(second),
            playbackTurn = 7, queueRevision = 10))
        var rendered = -1L
        var clears = 0
        val actions = mutableListOf<Pair<Int, QueueAction>>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val frame = state
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 380f, constraints.maxHeight / 900f)
                    CompositionLocalProvider(LocalDensity provides Density(density, 1.4f),
                        LocalPlayerMotion provides false, LocalQueueActive provides true,
                        LocalQueuePlacement provides QueuePlacement.Bottom) {
                        QueueContent(frame, { fail("Unexpected close") }, Modifier.size(355.dp, 880.dp),
                            onClear = { clears++ }) { row, action -> actions.add(row.index to action) }
                        SideEffect { rendered = frame.queueRevision }
                    }
                }
            }
        }
        fun focused() = WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
            .flatMap { it.semanticsOwner.rootSemanticsNode.nodes() }
        fun action(label: String) = focused().firstOrNull {
            it.config.getOrNull(SemanticsActions.OnClick) != null && (
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true)
        }?.config?.getOrNull(SemanticsActions.OnClick)?.action
        val more = "第 2 首 插播项 更多操作"
        val remove = "从队列移除第 2 首"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 6000
                    do {
                        var ready = false
                        scenario.onActivity { ready = rendered == state.queueRevision && condition() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(label)
                }
                fun click(label: String) {
                    await("Missing action $label") { action(label) != null }
                    scenario.onActivity { assertTrue(checkNotNull(action(label)).invoke()) }
                }
                await("Missing second row") { action(more) != null }
                lateinit var oldRow: () -> Boolean
                scenario.onActivity {
                    oldRow = focused().flatMap { it.config.getOrNull(SemanticsActions.CustomActions).orEmpty() }
                        .first { it.label == remove }.action
                }
                click(more)
                await("Missing priority menu") { action("取消插播") != null && action(remove) != null }
                lateinit var oldCancel: () -> Boolean
                scenario.onActivity {
                    oldCancel = checkNotNull(action("取消插播"))
                    state = state.copy(queueRevision = state.queueRevision + 2)
                }
                await("Row menu survived a replaced priority") {
                    action(more) != null && action("取消插播") == null && action(remove) == null
                }
                scenario.onActivity {
                    oldCancel()
                    oldRow()
                    assertTrue(actions.isEmpty())
                }
                click(more)
                click("取消插播")
                click("清空播放队列")
                await("Missing clear confirmation") { action("清空") != null }
                lateinit var oldClear: () -> Boolean
                scenario.onActivity {
                    oldClear = checkNotNull(action("清空"))
                    state = state.copy(queueRevision = state.queueRevision + 2)
                }
                await("Clear confirmation survived a replaced priority") {
                    action("清空播放队列") != null && action("清空") == null
                }
                scenario.onActivity {
                    oldClear()
                    assertEquals(0, clears)
                }
                click("清空播放队列")
                click("清空")
                scenario.onActivity {
                    assertEquals(1, clears)
                    assertEquals(listOf(1 to QueueAction.Cancel), actions)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.setInTouchMode(true)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun queueNavigationPreservesOccurrencesAndRejectsStaleActions() {
        val songs = MutableList(1024) { Track("fixture:$it", "样本 ${it + 1}", if (it % 2 == 0) "甲" else "乙") }
        songs[901] = songs[2]
        val data = PlaybackState(songs, 901, upcoming = listOf(songs[2], songs[3]))
        val actions = mutableListOf<Pair<Int, QueueAction>>()
        var active by mutableStateOf(true)
        var wide by mutableStateOf(false)
        var closed = 0
        var host: View? = null
        lateinit var mode: InputModeManager
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    host = LocalView.current
                    mode = LocalInputModeManager.current
                    Box(Modifier.fillMaxSize()) {
                        CompositionLocalProvider(LocalPlayerMotion provides false, LocalQueueActive provides active,
                            LocalQueuePlacement provides if (wide) QueuePlacement.Fold else QueuePlacement.Bottom) {
                            QueueContent(data, { closed++ }, Modifier.width(if (wide) 355.dp else 292.dp),
                                onClear = { fail("Unexpected clear") }) { row, action -> actions.add(row.index to action) }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.nodes().orEmpty()
        fun button(label: String) = nodes().firstOrNull {
            it.config.getOrNull(SemanticsActions.OnClick) != null &&
                (it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                    it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == label } == true)
        }
        fun field() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.SetText) != null }
        fun search(value: String) {
            assertTrue(checkNotNull(field()).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true)
        }
        fun row(index: Int) = nodes().firstOrNull {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == "播放第 ${index + 1} 首 ${songs[index].title}" &&
                it.boundsInRoot.height > 0f
        }
        fun click(node: SemanticsNode?) {
            assertTrue(checkNotNull(node).config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        fun key(code: Int, meta: Int = 0) {
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                assertTrue(checkNotNull(host).dispatchKeyEvent(KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0, meta)))
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 6000
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail(label)
                }
                await("Did not open on confirmed occurrence") {
                    row(901)?.config?.getOrNull(SemanticsProperties.Selected) == true
                }
                scenario.onActivity { mode.requestInputMode(InputMode.Keyboard) }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertTrue(button("搜索队列")!!.config[SemanticsActions.RequestFocus].action?.invoke() == true)
                    // Both complete key pairs run before composition can replace the button with the field.
                    repeat(2) { key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON) }
                }
                await("Two same-frame Ctrl+F presses must focus the mounted editor") {
                    field()?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                scenario.onActivity {
                    assertTrue(actions.isEmpty())
                    assertEquals(0, closed)
                    click(button("退出搜索"))
                }
                await("Exiting the editor must restore keyboard focus to the search button") {
                    field() == null && button("搜索队列")?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                scenario.onActivity { key(KeyEvent.KEYCODE_MOVE_END) }
                await("End did not focus the last row") {
                    row(1023)?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                scenario.onActivity { key(KeyEvent.KEYCODE_MOVE_HOME) }
                await("Home did not reveal the FIFO preview") { button("取消插播 样本 3，第 3 首") != null }
                scenario.onActivity {
                    click(button("取消插播 样本 3，第 3 首"))
                    click(button("搜索队列"))
                }
                await("Missing filter") { field() != null }
                scenario.onActivity { search("甲") }
                await("Filtering changed the queue order") { row(0) != null && row(1) == null }
                scenario.onActivity { click(button("定位当前歌曲")) }
                await("Locate chose a different duplicate or cleared the query") {
                    row(901)?.config?.getOrNull(SemanticsProperties.Selected) == true && field() != null
                }
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    val item = checkNotNull(row(901))
                    click(item)
                    val custom = item.config[SemanticsActions.CustomActions]
                    assertTrue(custom.single { it.label == "歌曲资料" }.action())
                    stale = custom.single { it.label.contains("移除") }.action
                    wide = true
                    search("乙")
                }
                await("Hidden current requires an explicit reset") { button("清除筛选并定位当前歌曲") != null }
                scenario.onActivity {
                    stale()
                    assertEquals(listOf(2 to QueueAction.Cancel, 901 to QueueAction.Play, 901 to QueueAction.Details), actions)
                    click(button("清除筛选并定位当前歌曲"))
                }
                await("Full queue did not restore the original occurrence") { field() == null && row(901) != null }
                scenario.onActivity { click(button("搜索队列")) }
                await("Search did not reopen") { field() != null }
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await("Back closed the queue before exiting search") { field() == null && closed == 0 }
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await("Queue did not handle second Back") { closed == 1 }
                scenario.onActivity { active = false }
                await("Outgoing row remains actionable") {
                    row(901)?.config?.getOrNull(SemanticsProperties.Disabled) != null
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.setInTouchMode(true)
        }
    }
}
