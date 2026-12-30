package cn.flc.bk

import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real dialog, synthetic descriptor outcomes. No picker, media permission or file access. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LocalFileCheckDeviceTest {
    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
    private fun nodes() = WindowInspector.getGlobalWindowViews().firstOrNull { it.isShown && it.hasWindowFocus() }
        ?.allViews?.filterIsInstance<RootForTest>()?.flatMap { it.semanticsOwner.rootSemanticsNode.all() }
        ?.toList().orEmpty()
    private fun SemanticsNode.shows(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(label) } == true
    private fun press(text: String) {
        val node = nodes().single { it.shows(text) && it.config.getOrNull(SemanticsActions.OnClick) != null }
        assertTrue(node.config[SemanticsActions.OnClick].action?.invoke() == true)
    }

    @Test fun manualInspectionStopsThenDropsAStaleResultAndRelinksOnlyTheChosenRow() {
        val tracks = (1..2).map {
            val uri = "content://example.test/document/$it"
            Track("local:$uri", uri, artist = "/storage/private", uri = uri)
        }
        val reads = AtomicInteger()
        val revision = mutableIntStateOf(0)
        val visible = mutableStateOf(true)
        var selected: Track? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                MaterialTheme {
                    if (visible.value) FileCheckPanel(tracks, revision.intValue, false,
                        current = { true }, latest = { tracks }, open = { raw ->
                            if (reads.incrementAndGet() == 2) awaitCancellation()
                            if (raw == tracks.first().uri) throw SecurityException(raw)
                            1L
                        }, recover = { selected = it }, dismiss = { visible.value = false })
                    else Text("已转交重选")
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun waitFor(text: String, minimumReads: Int = 0) {
                    val end = SystemClock.uptimeMillis() + 6_000
                    do {
                        var found = false
                        scenario.onActivity { found = nodes().any { it.shows(text) } }
                        if (found && reads.get() >= minimumReads) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("Missing check state: $text")
                }
                waitFor("开始检查")
                assertEquals(0, reads.get())
                scenario.onActivity { press("开始检查") }
                waitFor("已检查 1 / 2", minimumReads = 2)
                scenario.onActivity { press("停止检查") }
                waitFor("检查已停止")
                scenario.onActivity { press("重新检查") }
                waitFor("读取权限不足")
                scenario.onActivity {
                    assertTrue(nodes().none { it.shows("content://") || it.shows("/storage/") })
                    assertTrue(nodes().any { it.shows("可打开 1 个 · 待核对 1 个") })
                    revision.intValue++
                }
                waitFor("读取权限已变化")
                scenario.onActivity {
                    assertNull(selected)
                    press("重新检查")
                }
                waitFor("1 · 本地音乐")
                scenario.onActivity { press("重新选择") }
                waitFor("已转交重选")
                assertSame(tracks.first(), selected)
                assertEquals(6, reads.get())
            }
        } finally { monitor.removeLifecycleCallback(callback) }
    }
}
