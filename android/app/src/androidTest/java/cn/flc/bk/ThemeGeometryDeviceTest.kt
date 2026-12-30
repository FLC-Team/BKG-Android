package cn.flc.bk

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real text measurement and pointer dispatch. Nothing is picked, loaded or persisted. */
@RunWith(AndroidJUnit4::class)
class ThemeGeometryDeviceTest {
    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
    private fun SemanticsNode.layout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        assertTrue(config[SemanticsActions.GetTextLayoutResult].action?.invoke(results) == true)
        return results.single()
    }

    @Test fun themedHeadingsLeaveActionsReachableAndScrollablePreviewShowsBothSizes() {
        val current = palette(true)
        val proposed = parseTheme("""{"format":"betterkugou-theme","schemaVersion":1,
            "id":"example-layout","name":"示例","base":"dark","version":"1.0.0","tokens":{
            "--sidebar-radius":"0px","--radius-full":"6px","--spacing-lg":"40px",
            "--spacing-xl":"56px","--font-size-2xl":"40px","--font-size-xl":"32px",
            "--font-size-sm":"20px","--font-family":"system-ui, serif"}}""")
        var preview by mutableStateOf(false)
        val actions = mutableListOf<String>()
        var host: View? = null
        var pane = Rect.Zero
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = Density(minOf(constraints.maxWidth / 280f, constraints.maxHeight / 620f), 1.6f)
                    CompositionLocalProvider(LocalDensity provides density, LocalLayoutDirection provides LayoutDirection.Ltr) {
                        AppPalette(if (preview) current else proposed.palette, 1f) {
                            if (preview) Box(Modifier.size(280.dp, 260.dp)) {
                                ThemePreviewContent(current, proposed, replacing = true, message = null)
                            } else Column(Modifier.width(280.dp).onGloballyPositioned { pane = it.boundsInRoot() }) {
                                PageTitle("MUSIC", "发现音乐") {
                                    IconButton({ actions.add("搜索") }) { Icon(Icons.Default.Search, "搜索") }
                                    IconButton({ actions.add("刷新") }) { Icon(Icons.Default.Refresh, "刷新") }
                                }
                                Section("TRACKS", "最近常听", "全部榜单") { actions.add("全部榜单") }
                                SongTitle("普通曲目", MaterialTheme.colorScheme.onSurface)
                                SongTitle("夜航 (现场版)", MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.all().orEmpty()
        fun button(label: String) = nodes().single {
            it.config.getOrNull(SemanticsActions.OnClick) != null &&
                (it.text() == label || it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(label))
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
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(label)
                }
                await("Missing large themed heading") {
                    nodes().any { it.text() == "最近常听" && it.boundsInRoot.height > 0f }
                }
                scenario.onActivity {
                    val title = nodes().single { it.text() == "发现音乐." }
                    val group = nodes().single { it.text() == "最近常听" }
                    assertEquals(FontWeight.SemiBold, title.layout().layoutInput.style.fontWeight)
                    assertEquals(FontWeight.Medium, group.layout().layoutInput.style.fontWeight)
                    for (label in listOf("MUSIC", "普通曲目", "夜航", "(现场版)")) {
                        val text = nodes().single { it.text() == label }
                        assertEquals(label, FontWeight.Normal, text.layout().layoutInput.style.fontWeight)
                    }
                    for ((node, expected) in listOf(title to 40.sp, group to 32.sp)) {
                        val layout = node.layout()
                        val measured = "${node.text()} size=${layout.size} lines=${layout.lineCount} " +
                            "max=${layout.layoutInput.maxLines} w=${layout.didOverflowWidth} h=${layout.didOverflowHeight} " +
                            "pane=$pane bounds=${node.boundsInRoot} script=${layout.multiParagraph.width}x${layout.multiParagraph.height}"
                        assertEquals(expected, layout.layoutInput.style.fontSize)
                        assertFalse(measured, layout.hasVisualOverflow)
                        assertFalse(measured, layout.isLineEllipsized(layout.lineCount - 1))
                    }
                    val search = button("搜索").boundsInRoot
                    val refresh = button("刷新").boundsInRoot
                    val more = button("全部榜单").boundsInRoot
                    assertTrue(title.boundsInRoot.right <= search.left + 1)
                    assertTrue(search.right <= refresh.left + 1)
                    assertTrue(group.boundsInRoot.top >= maxOf(search.bottom, refresh.bottom, title.boundsInRoot.bottom))
                    assertEquals("Large section requires full pane", pane.width, group.boundsInRoot.width, 1f)
                    assertTrue("Expected a separate row: ${group.boundsInRoot} / $more", group.boundsInRoot.bottom <= more.top)
                    for (target in listOf(search, refresh, more)) {
                        assertTrue(target.height > 0 && target.width > 0)
                        assertTrue(target.left >= pane.left && target.right <= pane.right)
                        assertTrue(target.top >= pane.top && target.bottom <= pane.bottom)
                    }
                }
                val labels = listOf("搜索", "刷新", "全部榜单")
                for ((index, label) in labels.withIndex()) {
                    scenario.onActivity { tap(label) }
                    await("Action obscured: $label") { actions.size > index }
                }
                scenario.onActivity {
                    assertEquals(labels, actions)
                    preview = true
                }
                await("Preview did not measure") {
                    nodes().any { (it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke() ?: 0f) > 0f }
                }
                scenario.onActivity {
                    val rows = nodes()
                    assertEquals(listOf(30.sp, 40.sp), rows.filter { it.text() == "首页" }.map { it.layout().layoutInput.style.fontSize })
                    assertEquals(2, rows.count { it.text() == "宽屏侧栏" })
                    assertTrue(rows.any { it.text()?.contains("大标题 · 默认 → 40 sp") == true })
                    val scroll = rows.single { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                    val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
                    assertEquals(0f, range.value(), 0f)
                    assertTrue(scroll.config[SemanticsActions.ScrollBy].action?.invoke(0f, range.maxValue()) == true)
                }
                await("Replacement warning unreachable") {
                    val rows = nodes()
                    val range = rows.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }
                    range != null && range.value() >= range.maxValue() - 1f &&
                        rows.any { it.text() == "主题 ID 相同，应用后将更新原主题。" && it.boundsInRoot.height > 0f }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
