package cn.flc.bk

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the actual cards with a synthetic row that has neither a URI nor a catalogue ID.
 * Both the printed sleeve and the guest chart fallback require no media or login.
 */
@RunWith(AndroidJUnit4::class)
class HomeFeatureDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun largeTypePhoneAndSideBySideTabletKeepDistinctReachableActions() {
        var wide by mutableStateOf(false)
        val sample = Track("fixture:daily", "样本")
        val large = palette(false).copy(style = DesktopStyle(
            sizes = mapOf("font-size-2xl" to 40f, "font-size-xl" to 34f, "spacing-md" to 32f)))
        val clicks = mutableListOf<String>()
        var host: View? = null
        var input: InputModeManager? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                host = LocalView.current
                input = LocalInputModeManager.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val pane = if (wide) 660f else 240f
                    val height = if (wide) 360f else 1024f
                    val density = minOf(constraints.maxWidth / pane, constraints.maxHeight / height)
                    CompositionLocalProvider(LocalDensity provides Density(density, if (wide) 1.35f else 1.8f),
                        LocalWindowMotion provides wide) {
                        AppPalette(if (wide) palette(true) else large, 1f) {
                            if (wide) Row(Modifier.size(pane.dp, 356.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                DailyFeature(Modifier.weight(1.8f).fillMaxHeight(), null, null, false) { clicks.add("chart") }
                                RadioFeature(Modifier.weight(1f).fillMaxHeight(), true, false) { clicks.add("library") }
                            } else Column(Modifier.width(pane.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                DailyFeature(Modifier.fillMaxWidth(), "今日精选 · 12 首", sample, true) { clicks.add("daily") }
                                RadioFeature(Modifier.fillMaxWidth(), false, true) { clicks.add("radio") }
                            }
                        }
                    }
                }
            }
        }
        fun buttons() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty().filter {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Button && it.config.getOrNull(SemanticsActions.OnClick) != null
        }
        fun button(label: String) = buttons().single { it.config[SemanticsActions.OnClick].label == label }
        fun checkText(card: SemanticsNode, vararg labels: String) {
            val nodes = (host as RootForTest).semanticsOwner.unmergedRootSemanticsNode.tree()
            val panel = card.boundsInRoot
            for (label in labels) {
                val node = nodes.single { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == label }
                val output = mutableListOf<TextLayoutResult>()
                assertTrue(label, node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(output) == true)
                val text = output.single()
                val bounds = node.boundsInRoot
                val lines = 0 until text.lineCount
                val details = lines.joinToString { i ->
                    "${text.getLineStart(i)}..${text.getLineEnd(i)} x=${text.getLineLeft(i)}..${text.getLineRight(i)} " +
                        "y=${text.getLineTop(i)}..${text.getLineBottom(i)} ellipsis=${text.isLineEllipsized(i)}"
                }
                val report = "$label box=${text.size} paragraph=${text.multiParagraph.width}x${text.multiParagraph.height} " +
                    "w=${text.didOverflowWidth} h=${text.didOverflowHeight} bounds=$bounds panel=$panel lines=[$details]"
                assertFalse(report, text.hasVisualOverflow)
                assertTrue(report, text.lineCount > 0 && lines.none { text.isLineEllipsized(it) })
                assertEquals(report, 0, text.getLineStart(0))
                assertEquals(report, label.length, text.getLineEnd(lines.last))
                assertTrue(report, bounds.width >= text.size.width && bounds.height >= text.size.height)
                assertTrue(report, bounds.left >= panel.left && bounds.top >= panel.top &&
                    bounds.right <= panel.right && bounds.bottom <= panel.bottom)
            }
        }
        fun tap(label: String) {
            val point = button(label).boundsInRoot.center
            val start = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
                try { checkNotNull(host).dispatchTouchEvent(event) } finally { event.recycle() }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 5000L
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    fail(label)
                }
                await("Phone card layout") { buttons().size == 2 && buttons().all { it.boundsInRoot.height > 0f } }
                scenario.onActivity {
                    val daily = button("打开每日推荐")
                    val radio = button("打开私人 FM")
                    assertTrue(daily.boundsInRoot.bottom < radio.boundsInRoot.top)
                    assertEquals(listOf("每日推荐，今日精选 · 12 首"), daily.config[SemanticsProperties.ContentDescription])
                    checkText(daily, "每日推荐", "今天，\n听点喜欢的。", "今日精选 · 12 首")
                    checkText(radio, "PERSONAL RADIO", "猜你喜欢", "私人 FM · 随心听下去")
                    tap("打开每日推荐")
                }
                await("Daily tap") { clicks == listOf("daily") }
                scenario.onActivity { tap("打开私人 FM") }
                await("Radio tap") { clicks == listOf("daily", "radio") }
                scenario.onActivity { wide = true }
                await("Guest layout") {
                    buttons().size == 2 && buttons().any { it.config[SemanticsActions.OnClick].label == "打开音乐库" }
                }
                instrumentation.setInTouchMode(false)
                instrumentation.waitForIdleSync()
                // The UI thread can be idle before the window delivers its input-mode change.
                await("Keyboard input mode") {
                    host?.hasWindowFocus() == true && host?.isInTouchMode == false && input?.inputMode == InputMode.Keyboard
                }
                scenario.onActivity {
                    val chart = button("打开热门榜单")
                    val library = button("打开音乐库")
                    assertTrue(chart.boundsInRoot.right < library.boundsInRoot.left)
                    assertEquals(chart.boundsInRoot.height, library.boundsInRoot.height, 1f)
                    assertEquals(listOf("热门榜单，浏览热门榜单"), chart.config[SemanticsProperties.ContentDescription])
                    checkText(chart, "热门榜单", "今天，\n听点流行的。", "浏览热门榜单")
                    checkText(library, "MY COLLECTION", "随心听", "从本地音乐开始")
                    assertTrue(chart.config[SemanticsActions.RequestFocus].action?.invoke() == true)
                }
                await("Keyboard focus") { button("打开热门榜单").config.getOrNull(SemanticsProperties.Focused) == true }
                scenario.onActivity {
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        checkNotNull(host).dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER))
                    }
                }
                await("Chart Enter") { clicks == listOf("daily", "radio", "chart") }
                scenario.onActivity { assertTrue(button("打开音乐库").config[SemanticsActions.OnClick].action?.invoke() == true) }
                assertEquals(listOf("daily", "radio", "chart", "library"), clicks)
            }
        } finally {
            monitor.removeLifecycleCallback(created)
            instrumentation.setInTouchMode(true)
        }
    }
}
