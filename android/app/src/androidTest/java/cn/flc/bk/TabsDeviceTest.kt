package cn.flc.bk

import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic nine-tab library and adjacent field. No application model, persistence or media. */
@RunWith(AndroidJUnit4::class)
class TabsDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun revealSelectionAndBrowseFromKeyboardWithoutTakingFocusOrChangingSettings() {
        val labels = listOf("我喜欢", "账号歌单", "本地", "本机喜欢", "最近播放", "云端最近", "离线歌单", "关注歌手", "关注新作")
        var selected by mutableIntStateOf(8)
        var width by mutableIntStateOf(260)
        val chosen = mutableListOf<Int>()
        val field = FocusRequester()
        var editing = false
        var fieldKeys = 0
        var pane = Rect.Zero
        var density = 1f
        var root: RootForTest? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                root = LocalView.current as RootForTest
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    density = minOf(constraints.maxWidth / 280f, constraints.maxHeight / 340f)
                    CompositionLocalProvider(LocalDensity provides Density(density, 1.65f),
                        LocalLayoutDirection provides LayoutDirection.Ltr, LocalWindowMotion provides false) {
                        MaterialTheme {
                            Column(Modifier.width(width.dp).onGloballyPositioned { pane = it.boundsInRoot() }) {
                                BasicTextField("输入框", {}, readOnly = true, modifier = Modifier.focusRequester(field)
                                    .onFocusChanged { editing = it.isFocused }.onPreviewKeyEvent {
                                        if (it.nativeKeyEvent.keyCode != KeyEvent.KEYCODE_MOVE_END) false
                                        else { fieldKeys++; true }
                                    })
                                Tabs(labels, selected) { chosen.add(it); selected = it }
                            }
                            LaunchedEffect(Unit) { field.requestFocus() }
                        }
                    }
                }
            }
        }
        fun tabs() = root?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty().filter {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Tab
        }
        fun tab(index: Int) = tabs().singleOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == labels[index] } == true
        }
        fun visible(index: Int): Boolean {
            val item = tab(index) ?: return false
            val bounds = item.boundsInRoot
            return bounds.left >= pane.left - 1 && bounds.right <= pane.right + 1 &&
                bounds.width >= item.size.width - 1 && bounds.height >= 48 * density - 1 &&
                bounds.width >= 48 * density - 1
        }
        fun current(index: Int) = tab(index)?.config?.getOrNull(SemanticsProperties.Selected) == true &&
            tabs().count { it.config.getOrNull(SemanticsProperties.Selected) == true } == 1
        fun focused(index: Int) = visible(index) && tab(index)?.config?.getOrNull(SemanticsProperties.Focused) == true
        fun press(code: Int, cancel: Boolean = false) {
            val owner = checkNotNull(root)
            val down = KeyEvent(KeyEvent.ACTION_DOWN, code)
            val up = KeyEvent(KeyEvent.ACTION_UP, code)
            owner.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(down))
            owner.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(
                if (cancel) KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED) else up))
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 5000L
                    do {
                        var done = false
                        scenario.onActivity { done = condition() }
                        if (done) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    fail(label)
                }
                await("Last tab must be visible with field still focused") { editing && current(8) && visible(8) }
                scenario.onActivity {
                    press(KeyEvent.KEYCODE_MOVE_END)
                    assertEquals(2, fieldKeys)
                    assertTrue(chosen.isEmpty())
                    selected = 0
                }
                await("Programmatic selection") { editing && current(0) && visible(0) }
                scenario.onActivity { selected = 8 }
                await("Reveal last tab again") { editing && current(8) && visible(8) }
                scenario.onActivity { width = 168 }
                await("Shrinking the pane clips neither the active tab nor its label") {
                    pane.width <= 168 * density + 1 && editing && current(8) && visible(8)
                }
                scenario.onActivity {
                    assertTrue(checkNotNull(tab(8)).config[SemanticsActions.RequestFocus].action?.invoke() == true)
                }
                await("Keyboard focus") { !editing && focused(8) }
                fun move(key: Int, index: Int) {
                    scenario.onActivity { press(key) }
                    await("Key $key should reveal ${labels[index]}") { focused(index) }
                }
                move(KeyEvent.KEYCODE_MOVE_HOME, 0)
                move(KeyEvent.KEYCODE_DPAD_RIGHT, 1)
                move(KeyEvent.KEYCODE_DPAD_LEFT, 0)
                move(KeyEvent.KEYCODE_DPAD_LEFT, 8)
                move(KeyEvent.KEYCODE_DPAD_RIGHT, 0)
                scenario.onActivity {
                    assertTrue(current(8))
                    press(KeyEvent.KEYCODE_SPACE, cancel = true)
                    assertTrue(chosen.isEmpty())
                    press(KeyEvent.KEYCODE_ENTER)
                }
                await("Commit a single selection") { current(0) && chosen == listOf(0) }
                move(KeyEvent.KEYCODE_MOVE_END, 8)
                scenario.onActivity { press(KeyEvent.KEYCODE_SPACE) }
                await("Space commits once") { current(8) && chosen == listOf(0, 8) }
                scenario.onActivity {
                    assertTrue(checkNotNull(tab(0)).config[SemanticsActions.OnClick].action?.invoke() == true)
                }
                await("Accessibility selection takes precedence over stale focus") {
                    current(0) && visible(0) && chosen == listOf(0, 8, 0)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.setInTouchMode(true)
        }
    }
}
