package cn.flc.bk

import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the actual main destinations in a narrow phone, a compact rail and an expanded
 * rail. The substitute content has no subscriptions to the actual library or media.
 */
@RunWith(AndroidJUnit4::class)
class MainNavigationDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun largeTextKeyboardAndAccessibilityFollowTheVisibleDestinationOnly() {
        var selected by mutableStateOf<Int?>(0)
        var rail by mutableStateOf(false)
        var expanded by mutableStateOf(false)
        var rtl by mutableStateOf(false)
        var motion by mutableStateOf(false)
        var dialog by mutableStateOf(false)
        var window: android.view.View? = null
        var bounds = Rect.Zero
        var px = 1f
        var root: RootForTest? = null
        val calls = mutableListOf<Int>()
        val live = mutableSetOf<Int>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                window = LocalView.current
                root = LocalView.current as RootForTest
                if (dialog) androidx.compose.ui.window.Dialog({ dialog = false }) { Text("暂时离开") }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    px = minOf(constraints.maxWidth / 250f, constraints.maxHeight / 600f)
                    CompositionLocalProvider(LocalDensity provides Density(px, 1.8f),
                        LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                        LocalWindowMotion provides motion) {
                        MaterialTheme {
                            Column {
                                val choose: (Int) -> Unit = { calls.add(it); selected = it }
                                Box(Modifier.width(240.dp).heightIn(max = 520.dp)
                                    .onGloballyPositioned { bounds = it.boundsInRoot() }) {
                                    if (rail) TabletRail(expanded, { expanded = it }, 8.dp, selected, choose,
                                        RailProfileTarget.Mine, RailLibrary(null, null, false, false, emptyList(), emptyList()),
                                        {}, {}, {}, {}, {}, {})
                                    else MainNavigation(selected, choose)
                                }
                                val id = selected ?: 4
                                DestinationPage(id, Modifier.size(120.dp, 48.dp), true) {
                                    DisposableEffect(id) {
                                        assertTrue(live.isEmpty())
                                        live.add(id)
                                        onDispose { live.remove(id) }
                                    }
                                    Text("样本$id")
                                }
                            }
                        }
                    }
                }
            }
        }
        fun tabs() = root?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty().filter {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Tab
        }
        fun current(index: Int?): Boolean {
            val buttons = tabs()
            val expected = if (rail) listOf("主页", "我的音乐", "我的") else listOf("首页", "我的")
            val routes = if (rail) listOf(0, 2, 3) else listOf(0, 3)
            val selectedRoute = if (!rail && index == 2) 3 else index
            return buttons.size == expected.size && live == setOf(index ?: 4) && buttons.withIndex().all { (i, button) ->
                val box = button.boundsInRoot
                (button.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text
                    ?: button.config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull()) == expected[i] &&
                    button.config.getOrNull(SemanticsProperties.Selected) == (routes[i] == selectedRoute) &&
                    box.width >= 48 * px - 1 && box.height >= 48 * px - 1 &&
                    box.left >= bounds.left - 1 && box.right <= bounds.right + 1
            }
        }
        fun press(code: Int) {
            for (event in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                checkNotNull(root).sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(KeyEvent(event, code)))
            }
        }
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(false)
        runner.waitForIdleSync()
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 5000
                    do {
                        var pass = false
                        scenario.onActivity { pass = condition() }
                        if (pass) return
                        SystemClock.sleep(25)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail(label)
                }
                await("Phone selection") { current(0) && window?.hasWindowFocus() == true }
                scenario.onActivity { assertTrue(tabs()[0].config[SemanticsActions.RequestFocus].action!!.invoke()) }
                await("Keyboard focus") { tabs()[0].config.getOrNull(SemanticsProperties.Focused) == true }
                scenario.onActivity { press(KeyEvent.KEYCODE_MOVE_END) }
                await("Focus alone does not open another page") {
                    tabs().last().config.getOrNull(SemanticsProperties.Focused) == true && current(0) && calls.isEmpty()
                }
                scenario.onActivity {
                    checkNotNull(root).sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE)))
                    dialog = true
                }
                await("Dialog took window focus") { window?.hasWindowFocus() == false }
                scenario.onActivity { dialog = false }
                await("Original focus returned") { window?.hasWindowFocus() == true }
                scenario.onActivity {
                    checkNotNull(root).sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(
                        KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE)))
                    assertTrue(calls.isEmpty())
                }
                scenario.onActivity { press(KeyEvent.KEYCODE_SPACE) }
                await("Keyboard selection") { current(3) && calls == listOf(3) }
                scenario.onActivity { rtl = true; selected = null }
                await("Search has no selection in RTL") {
                    current(null) && tabs()[0].boundsInRoot.left > tabs().last().boundsInRoot.left
                }
                scenario.onActivity { selected = 2 }
                await("Phone library belongs to Mine") { current(2) }
                scenario.onActivity { rail = true; selected = 0; motion = true }
                await("Compact rail") { current(0) && tabs()[0].boundsInRoot.bottom < tabs()[1].boundsInRoot.top }
                scenario.onActivity { assertTrue(tabs()[1].config[SemanticsActions.OnClick].action!!.invoke()) }
                await("Accessibility selection") { current(2) && calls == listOf(3, 2) }
                scenario.onActivity { expanded = true; rtl = false; motion = false }
                await("Expanded rail") { current(2) && tabs().last().boundsInRoot.width > 155 * px }
                scenario.onActivity { assertTrue(tabs().first().config[SemanticsActions.RequestFocus].action!!.invoke()) }
                await("Rail keyboard focus") { tabs().first().config.getOrNull(SemanticsProperties.Focused) == true }
                scenario.onActivity {
                    checkNotNull(root).sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                    dialog = true
                }
                await("Dialog above rail") { window?.hasWindowFocus() == false }
                scenario.onActivity { dialog = false }
                await("Rail regained focus") { window?.hasWindowFocus() == true }
                scenario.onActivity {
                    checkNotNull(root).sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(
                        KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                    assertEquals(listOf(3, 2), calls)
                    press(KeyEvent.KEYCODE_ENTER)
                }
                await("Rail activates on a new press only") { current(0) && calls == listOf(3, 2, 0) }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
            runner.setInTouchMode(true)
        }
    }
}
