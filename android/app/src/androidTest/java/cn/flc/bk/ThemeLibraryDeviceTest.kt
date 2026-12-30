package cn.flc.bk

import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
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

/** Only the isolated library is composed. Simulate confirmed changes in memory without editing settings. */
@RunWith(AndroidJUnit4::class)
class ThemeLibraryDeviceTest {
    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
    private fun SemanticsNode.has(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { label in it.text } == true

    @Test fun equalColorsKeepDistinctTargetsWhenSearchingByIdAndNameInAShortWindow() {
        val colors = palette(false)
        val first = PersonalTheme(colors, identity = PackageIdentity("test-bridge", "浮桥"))
        val second = PersonalTheme(colors, identity = PackageIdentity("test-cove", "浅湾"))
        var choice by mutableStateOf(AppearanceChoice().activate(second).activate(first))
        val used = mutableListOf<PersonalTheme>()
        val removed = mutableListOf<PersonalTheme>()
        var short by mutableStateOf(false)
        var pane = Rect.Zero
        var host: View? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val width = if (short) 480 else 320
                    val height = if (short) 244 else 460
                    val fitted = Density(
                        minOf(constraints.maxWidth.toFloat() / width, constraints.maxHeight.toFloat() / height),
                        if (short) 1.5f else 1f
                    )
                    CompositionLocalProvider(LocalDensity provides fitted) {
                        AppPalette(choice.resolved(false), 1f) {
                            Box(Modifier.size(width.dp, height.dp).onGloballyPositioned { pane = it.boundsInRoot() }) {
                                ThemeLibraryContent(choice, busy = false, onUse = {
                                    used += it
                                    choice = choice.activate(it)
                                }, onRemove = {
                                    removed += it
                                    choice = choice.removeTheme(it)
                                })
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.all().orEmpty()
        fun buttons(label: String) = nodes().filter {
            it.has(label) && it.config.getOrNull(SemanticsActions.OnClick) != null &&
                it.config.getOrNull(SemanticsActions.SetText) == null
        }
        fun field() = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        fun filter(value: String) {
            assertTrue(field().config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true)
        }
        fun press(label: String) {
            val target = buttons(label).single()
            assertTrue(label, target.config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        fun filtered(visible: PersonalTheme, absent: PersonalTheme) =
            buttons(visible.label).size == 1 && buttons(absent.label).isEmpty() && buttons("移除").size == 1
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(message: String, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(message)
                }
                await("Same-colored packages must both appear") {
                    nodes().any { it.has("搜索名称或 ID") } && buttons(first.label).size == 1 &&
                        buttons(second.label).size == 1 && buttons("移除").size == 2
                }
                scenario.onActivity {
                    assertTrue(choice.current(first))
                    assertFalse(choice.current(second))
                    assertTrue(buttons(first.label).single().has("test-bridge"))
                    assertTrue(buttons(second.label).single().has("test-cove"))
                    assertTrue(buttons(first.label).single().has("使用中"))
                    assertFalse(buttons(second.label).single().has("使用中"))
                    filter("  COVE  ")
                }
                await("ID search did not isolate the archived theme") { filtered(second, first) }
                scenario.onActivity { press(second.label) }
                await("Selecting the archive did not change the active package") {
                    used == listOf(second) && choice.current(second) && !choice.current(first) &&
                        buttons(second.label).singleOrNull()?.has("使用中") == true
                }
                scenario.onActivity {
                    assertTrue(removed.isEmpty())
                    filter("")
                }
                await("Clearing search did not restore both packages") {
                    buttons(first.label).size == 1 && buttons(second.label).size == 1 && buttons("移除").size == 2
                }
                scenario.onActivity { short = true }
                await("Short window did not remeasure") { pane.width > pane.height && !pane.isEmpty }
                scenario.onActivity { filter("浮桥") }
                await("Name search did not isolate the former active package") { filtered(first, second) }
                scenario.onActivity {
                    val search = field().boundsInRoot
                    val select = buttons(first.label).single().boundsInRoot
                    val remove = buttons("移除").single().boundsInRoot
                    for (target in listOf(search, select, remove)) {
                        assertTrue("Target $target clipped in $pane", !target.isEmpty &&
                            target.left >= pane.left && target.top >= pane.top &&
                            target.right <= pane.right && target.bottom <= pane.bottom)
                    }
                    assertFalse(search.overlaps(select))
                    assertFalse(search.overlaps(remove))
                    assertFalse(select.overlaps(remove))
                    press("移除")
                }
                await("Wrong removal target or selection lost") {
                    removed == listOf(first) && choice.current(second) && choice.personalThemes == listOf(second) &&
                        nodes().any { it.has("没有匹配的主题") } && buttons("移除").isEmpty()
                }
                scenario.onActivity { filter("") }
                await("Unexpected result after removal") { filtered(second, first) }
                scenario.onActivity {
                    assertEquals(listOf(second), used)
                    assertEquals(listOf(first), removed)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
