package cn.flc.bk

import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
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
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the disclosure independently from the document picker and real appearance settings. */
@RunWith(AndroidJUnit4::class)
class ThemeColorChangesDeviceTest {
    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
    private fun SemanticsNode.has(value: String) = config.getOrNull(SemanticsProperties.Text)?.any {
        it.text.contains(value)
    } == true

    @Test fun compactComparisonCanExpandRotateScrollToResetsAndCollapseInLargeType() {
        val current = palette(true).copy(lyrics = mapOf("translation" to 0xff556677.toInt()))
        val sample = parseTheme("""{"format":"betterkugou-theme","schemaVersion":1,
            "id":"color-example","name":"配色示例","base":"dark","version":"1.0.0","tokens":{
            "--color-primary":"#eeddff","--color-on-primary":"#eeddfe","--color-error":"#ff1122",
            "--lyric-line":"#aabbcc44","--unsupported":"PRIVATE_MARKER"}}""")
        var host: View? = null
        var density = 1f
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    density = minOf(constraints.maxWidth / 264f, constraints.maxHeight / 244f)
                    CompositionLocalProvider(LocalDensity provides Density(density, 1.8f)) {
                        AppPalette(current, 1f) {
                            Column(Modifier.size(264.dp, 244.dp).verticalScroll(rememberScrollState())) {
                                ThemeColorChanges(current, sample)
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.all().orEmpty()
        fun toggle() = nodes().singleOrNull { it.has("配色变化 · 5 项") && it.config.contains(SemanticsActions.OnClick) }
        fun scroll() = nodes().single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
        fun properties() = scroll().config[SemanticsProperties.VerticalScrollAxisRange]
        fun expanded() = toggle()?.config?.getOrNull(SemanticsProperties.StateDescription) == "已展开"
        fun alphaValue() = (host as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode?.all()
            ?.singleOrNull { it.has("导入后 #aabbcc44") }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun await(reason: String, ready: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 5000L
            do {
                var done = false
                instrumentation.runOnMainSync { done = ready() }
                if (done) return
                SystemClock.sleep(25)
            } while (SystemClock.uptimeMillis() < deadline)
            fail(reason)
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("Missing comparison") { toggle() != null && nodes().any { it.has("#eeddfe 调整为 #000000") } }
                instrumentation.runOnMainSync {
                    assertFalse(expanded())
                    assertFalse(nodes().any { it.has("界面 · 错误提示") || it.has("PRIVATE_MARKER") })
                    val button = checkNotNull(toggle())
                    assertTrue(button.size.height >= 48 * density - 1)
                    assertTrue(button.config[SemanticsActions.OnClick].action?.invoke() == true)
                }
                await("Missing color values") {
                    expanded() && nodes().any { it.has("导入后 #aabbcc44") } && properties().maxValue() > 0f
                }
                var previous: View? = null
                instrumentation.runOnMainSync { previous = host }
                scenario.recreate()
                await("Expanded comparison was not restored") {
                    host !== previous && host?.isAttachedToWindow == true && expanded() &&
                        nodes().any { it.has("导入后 #000000") } &&
                        properties().maxValue() > 0f && properties().maxValue() < Int.MAX_VALUE.toFloat() &&
                        (alphaValue()?.size?.width ?: 0) > 0
                }
                instrumentation.runOnMainSync {
                    assertTrue(scroll().config[SemanticsActions.ScrollBy].action?.invoke(0f, properties().maxValue()) == true)
                }
                await("Last reset must be reachable") {
                    properties().value() >= properties().maxValue() - 1f &&
                        nodes().any { it.has("当前 #556677") && it.has("导入后 跟随默认") && !it.boundsInRoot.isEmpty }
                }
                await("Alpha value must be measured and visible after scrolling") {
                    val value = alphaValue() ?: return@await false
                    value.size.height > 0 && value.boundsInRoot.height >= value.size.height - 1f
                }
                instrumentation.runOnMainSync {
                    val leaf = checkNotNull(alphaValue())
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(leaf.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true)
                    val layout = layouts.single()
                    val report = "size=${layout.size} node=${leaf.size} visible=${leaf.boundsInRoot} " +
                        "paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height} " +
                        "widthOverflow=${layout.didOverflowWidth} heightOverflow=${layout.didOverflowHeight} " +
                        "lines=${layout.lineCount} constraints=${layout.layoutInput.constraints}"
                    assertFalse(report, layout.hasVisualOverflow)
                    assertTrue(report, leaf.boundsInRoot.width >= layout.size.width - 1f)
                    assertTrue(report, leaf.boundsInRoot.height >= layout.size.height - 1f)
                    assertEquals(report, "导入后 #aabbcc44".length, layout.getLineEnd(layout.lineCount - 1))
                    assertFalse(report, layout.isLineEllipsized(layout.lineCount - 1))
                    assertTrue(scroll().config[SemanticsActions.ScrollBy].action?.invoke(0f, -properties().maxValue()) == true)
                }
                await("Unreachable toggle") { properties().value() <= 1f && toggle()?.boundsInRoot?.isEmpty == false }
                instrumentation.runOnMainSync {
                    assertTrue(checkNotNull(toggle()).config[SemanticsActions.OnClick].action?.invoke() == true)
                }
                await("Expanded details survived collapse") {
                    !expanded() && nodes().none { it.has("导入后 #aabbcc44") || it.has("当前 #556677") }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
