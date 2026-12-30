package cn.flc.bk

import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic rows and a real choice sheet. No changes to saved preferences or overlay access. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SettingsRowsDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun nodes(merged: Boolean) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap {
            val owner = it.semanticsOwner
            (if (merged) owner.rootSemanticsNode else owner.unmergedRootSemanticsNode).tree()
        }
    private fun actions() = nodes(true).filter { SemanticsActions.OnClick in it.config }.toList()

    private fun SemanticsNode.has(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(label) } == true

    private fun SemanticsNode.press() {
        assertTrue(config[SemanticsActions.OnClick].action?.invoke() == true)
    }

    @Test fun largeTextKeepsOneSwitchTargetAndReturnsTheSelectedChoiceToItsRow() {
        var scale = 1f
        var links = 0
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    scale = minOf(constraints.maxWidth / 260f, constraints.maxHeight / 480f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1.6f),
                        LocalLayoutDirection provides LayoutDirection.Ltr, LocalWindowMotion provides false) {
                        SettingsSurface(sky = true) {
                            Column(Modifier.width(240.dp)) {
                                var checked by remember { mutableStateOf(false) }
                                var index by remember { mutableIntStateOf(0) }
                                SettingsToggle("测试开关", checked, enabled = !checked, detail = "整行可点") { checked = it }
                                SettingsDivider()
                                SettingsLink("样式预览") { links++ }
                                SettingsDivider()
                                SettingsChoice("启动页面", listOf("推荐首页", "本机喜欢"), index, "下次启动生效") { index = it }
                            }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, ready: List<SemanticsNode>.() -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var found = false
                        scenario.onActivity { found = actions().ready() }
                        if (found) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("Missing settings state: $label")
                }
                await("rows") { size == 3 && all { it.boundsInRoot.height > 0f } }
                scenario.onActivity {
                    val rows = actions()
                    val toggle = rows.single { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch }
                    assertTrue(toggle.has("测试开关") && toggle.has("整行可点"))
                    assertEquals(ToggleableState.Off, toggle.config[SemanticsProperties.ToggleableState])
                    for (row in rows) {
                        assertEquals(240f * scale, row.boundsInRoot.width, 1f)
                        assertTrue(row.boundsInRoot.height >= 48f * scale - 1f)
                    }
                    val labels = nodes(false).toList()
                    fun bounds(text: String) = labels.single { it.has(text) }.boundsInRoot
                    val title = bounds("启动页面")
                    val value = bounds("推荐首页")
                    assertEquals(title.left, value.left, 1f)
                    assertTrue(value.top >= title.bottom && bounds("下次启动生效").top >= value.bottom)
                    toggle.press()
                }
                await("disabled after enabling") {
                    singleOrNull { it.has("测试开关") }?.config?.let {
                        SemanticsProperties.Disabled in it && it.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
                    } == true
                }
                scenario.onActivity {
                    actions().single { it.has("样式预览") }.press()
                    assertEquals(1, links)
                    actions().single { it.has("启动页面") && it.has("推荐首页") }.press()
                }
                await("choice sheet") { any { it.has("本机喜欢") && it.boundsInRoot.height > 0f } }
                scenario.onActivity {
                    assertTrue(actions().single { it.has("推荐首页") }.config[SemanticsProperties.Selected])
                    actions().single { it.has("本机喜欢") }.press()
                }
                await("updated value") { any { it.has("启动页面") && it.has("本机喜欢") && !it.has("推荐首页") } }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
        }
    }
}
