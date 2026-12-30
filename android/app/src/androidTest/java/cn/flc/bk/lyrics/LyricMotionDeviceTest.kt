package cn.flc.bk.lyrics

import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Inspect the actual text layer separately from its unscaled row. A controlled clock
 * exercises normal advancement and interrupted movement without an audio session.
 */
@RunWith(AndroidJUnit4::class)
class LyricMotionDeviceTest {
    @Test fun shiftAndScrubKeepTheFullRowReachableAndReturnTheTextToCenter() {
        val lines = List(18) { LyricLine(it * 2_000L, "方格 $it") }
        val fixed = LyricSettings(size = 24, fitLyricSize = false, spacing = 12)
        var sample by mutableStateOf(LoadedLyrics(LyricTimeline(lines), "motion", fixed))
        val time = mutableLongStateOf(lines[4].startMs)
        var preview by mutableStateOf(false)
        var motion by mutableStateOf(true)
        var seek by mutableLongStateOf(0L)
        var root: RootForTest? = null
        var density = 1f
        lateinit var list: LazyListState
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                root = LocalView.current as RootForTest
                density = LocalDensity.current.density
                list = rememberLazyListState()
                CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LyricList(sample, time, onSeek = { fail("Unexpected seek") },
                                modifier = Modifier.requiredSize(300.dp, 352.dp), visible = true,
                                animated = motion, previewing = preview, onInteraction = {}, state = list,
                                seekRevision = seek, mirrorWheel = false)
                        }
                    }
                }
            }
        }
        fun text(node: SemanticsNode, index: Int): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == lines[index].text } == true)
                return node
            return node.children.firstNotNullOfOrNull { text(it, index) }
        }
        fun textStyle(node: SemanticsNode?): androidx.compose.ui.text.TextStyle? {
            val layouts = mutableListOf<TextLayoutResult>()
            node?.config?.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            return layouts.singleOrNull()?.layoutInput?.style
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun expect(index: Int, scaled: Boolean, sp: Int = 24) {
                    val end = SystemClock.uptimeMillis() + 5_000
                    var observed = "not attached"
                    val values = if (scaled) listOf(.95f / 1.125f, 1f, .92f / 1.125f) else listOf(1f, 1f, 1f)
                    do {
                        var matched = false
                        scenario.onActivity {
                            val node = root?.semanticsOwner?.unmergedRootSemanticsNode ?: return@onActivity
                            val layout = list.layoutInfo
                            val visible = layout.visibleItemsInfo.filter { abs(it.index - index) <= 1 }
                            val item = visible.firstOrNull { it.index == index } ?: return@onActivity
                            val texts = (index - 1..index + 1).map { text(node, it) }
                            val widths = texts.map { it?.boundsInRoot?.width ?: 0f }
                            val styles = texts.map { textStyle(it) }
                            val weights = styles.map { it?.fontWeight }
                            val center = item.offset + item.size / 2
                            observed = "weights=$weights widths=$widths center=$center heights=${visible.map { it.size / density }}"
                            matched = abs(center) <= 1 && !list.isScrollInProgress &&
                                weights == listOf(FontWeight.Normal, FontWeight.SemiBold, FontWeight.Normal) &&
                                styles.all { it?.fontSize?.value == sp * 1.125f } &&
                                visible.size == 3 && visible.all { it.size == item.size &&
                                    it.size >= maxOf(48f, if (sp == 24) 65f else 29f + sp * 1.125f * 1.35f) * density } &&
                                widths[1] > 0f && widths.indices.all { abs(widths[it] / widths[1] - values[it]) < .015f }
                        }
                        if (matched) return
                        SystemClock.sleep(20)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("index=$index scaled=$scaled $observed")
                }
                expect(4, true)
                var fitted = 0
                scenario.onActivity { activity ->
                    val screen = activity.resources.configuration
                    fitted = LyricSettings().forViewport(screen.screenWidthDp, screen.screenHeightDp).size
                    sample = sample.copy(settings = LyricSettings())
                }
                expect(4, true, fitted)
                scenario.onActivity { sample = sample.copy(settings = fixed) }
                expect(4, true)
                scenario.onActivity { time.longValue = lines[5].startMs }
                expect(5, true)
                scenario.onActivity { time.longValue = lines[6].startMs }
                scenario.onActivity {
                    preview = true
                    time.longValue = lines[10].startMs
                }
                // Scrubbing retains the desktop depth while it follows the finger.
                expect(10, true)
                scenario.onActivity {
                    preview = false
                    time.longValue = lines[5].startMs
                }
                expect(5, true)
                scenario.onActivity {
                    time.longValue = lines[4].startMs
                    seek++
                }
                expect(4, true)
                scenario.onActivity { motion = false }
                expect(4, false)
                scenario.onActivity {
                    preview = true
                    time.longValue = lines[10].startMs
                }
                expect(10, false)
                scenario.onActivity {
                    val cache = LyricBlur(density)
                    assertNull(cache.effect(0f))
                    if (Build.VERSION.SDK_INT >= 31) {
                        assertNotNull(cache.effect(1f))
                        assertSame(cache.effect(1f), cache.effect(1.01f))
                        assertNotSame(cache.effect(1f), cache.effect(2f))
                    } else assertNull(cache.effect(1f))
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
