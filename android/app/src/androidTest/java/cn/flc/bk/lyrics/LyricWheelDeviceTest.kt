package cn.flc.bk.lyrics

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
import androidx.compose.ui.text.style.TextAlign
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
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Inspect actual text positions using synthetic captions and an explicitly controlled motion
 * policy. No playback service, stored preferences or device animator settings are involved.
 */
@RunWith(AndroidJUnit4::class)
class LyricWheelDeviceTest {
    @Test fun longCaptionsFlattenOnlyTheVisiblePageAndTheWheelMirrorsWithoutMovingTheCursor() {
        val tall = 14
        val lines = List(30) { index ->
            LyricLine(index * 2_000L, "色块 $index",
                translation = if (index == tall) (1..12).joinToString("\n") { "示例 $it" } else "")
        }
        var loaded by mutableStateOf(LoadedLyrics(LyricTimeline(lines), "fixture", LyricSettings(size = 18, wheel = true)))
        val time = mutableLongStateOf(lines[5].startMs)
        var seek by mutableLongStateOf(0L)
        var mirror by mutableStateOf(false)
        var motion by mutableStateOf(true)
        var root: RootForTest? = null
        lateinit var list: LazyListState
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                root = LocalView.current as RootForTest
                list = rememberLazyListState()
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LyricList(loaded, time, onSeek = { fail("Unexpected seek") },
                                modifier = Modifier.requiredSize(300.dp, 356.dp), visible = true,
                                animated = motion, previewing = false, onInteraction = {}, state = list,
                                seekRevision = seek, mirrorWheel = mirror)
                        }
                    }
                }
            }
        }
        fun textCenter(node: SemanticsNode, index: Int): Float? {
            if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == lines[index].text } == true) {
                return node.boundsInRoot.takeUnless { it.isEmpty }?.center?.x
            }
            return node.children.firstNotNullOfOrNull { textCenter(it, index) }
        }
        // Each text fills the same width. Only the wheel displaces the preceding row sideways.
        fun displacement(index: Int): Float? {
            val node = root?.semanticsOwner?.unmergedRootSemanticsNode ?: return null
            val info = list.layoutInfo
            val row = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return null
            if (abs(2 * row.offset + row.size - info.viewportStartOffset - info.viewportEndOffset) > 2) return null
            if (index == tall - 1 && info.visibleItemsInfo.none {
                    it.index == tall && it.size > info.viewportSize.height / 3
                }) return null
            val center = textCenter(node, index) ?: return null
            return (textCenter(node, index - 1) ?: return null) - center
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun expect(index: Int, direction: Int) {
                    val deadline = SystemClock.uptimeMillis() + 5000
                    var dx: Float? = null
                    do {
                        scenario.onActivity { dx = displacement(index) }
                        val offset = dx
                        if (offset != null && (if (direction == 0) abs(offset) < .5f else offset * direction > .5f)) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail("Row $index expected wheel direction $direction, observed displacement $dx")
                }
                fun go(index: Int) = scenario.onActivity {
                    time.longValue = lines[index].startMs
                    seek++
                }
                expect(5, -1)
                go(tall - 1)
                expect(tall - 1, 0)
                go(23)
                expect(23, -1)
                scenario.onActivity { mirror = true }
                expect(23, 1)
                go(tall - 1)
                expect(tall - 1, 0)
                go(5)
                expect(5, 1)
                scenario.onActivity { motion = false }
                expect(5, 0)
                scenario.onActivity { motion = true }
                expect(5, 1)
                scenario.onActivity {
                    loaded = loaded.copy(settings = loaded.settings.copy(
                        wheelOpening = "left", wheelArcDegrees = 36, wheelSpacingPercent = 100, wheelPace = "soft"))
                }
                expect(5, -1)
                // No seek revision on a normal line change. The entire wheel should settle.
                scenario.onActivity { time.longValue = lines[6].startMs }
                expect(6, -1)
                scenario.onActivity {
                    mirror = false
                    loaded = loaded.copy(settings = loaded.settings.copy(
                        wheelOpening = "right", wheelArcDegrees = 144, wheelSpacingPercent = 150, wheelPace = "old"))
                }
                expect(6, 1)
                scenario.onActivity { time.longValue = lines[7].startMs }
                expect(7, 1)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    @Test fun captionsAndBreakFollowEndAlignmentAndPreviewCannotActivateLyrics() {
        val lines = List(9) { index ->
            LyricLine(index * 4_000L + (if (index > 4) 20_000L else 0L), "图形 $index", endMs = if (index == 4) 16_500L else null,
                reading = "读音 $index", translation = "Shape $index")
        }
        val timeline = LyricTimeline(lines)
        val time = mutableLongStateOf(16_000L)
        var settings by mutableStateOf(LyricSettings(size = 18, wheel = true, centered = false,
            alignEnd = true, reading = true, wheelOpening = "left"))
        var preview by mutableStateOf(false)
        var visible by mutableStateOf(true)
        var root: RootForTest? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                root = LocalView.current as RootForTest
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LyricList(LoadedLyrics(timeline, "fixture", settings), time,
                                onSeek = { fail("Unexpected seek") },
                                modifier = Modifier.requiredSize(300.dp, 368.dp), visible = visible,
                                animated = true, previewing = preview, onInteraction = {},
                                state = rememberLazyListState(), seekRevision = 0L, mirrorWheel = true)
                        }
                    }
                }
            }
        }
        fun find(text: String, node: SemanticsNode?): SemanticsNode? {
            if (node == null) return null
            if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
            return node.children.firstNotNullOfOrNull { find(text, it) }
        }
        fun layout(text: String): TextLayoutResult? {
            val item = find(text, root?.semanticsOwner?.unmergedRootSemanticsNode) ?: return null
            val layouts = mutableListOf<TextLayoutResult>()
            item.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            return layouts.singleOrNull()
        }
        fun accepts(text: String) = find(text, root?.semanticsOwner?.rootSemanticsNode)
            ?.config?.getOrNull(SemanticsActions.OnClick) != null
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(description: String, check: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 5_000
                    do {
                        var ok = false
                        scenario.onActivity { ok = check() }
                        if (ok) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail(description)
                }
                val labels = listOf("图形 4", "读音 4", "Shape 4")
                await("end alignment or arc limits") {
                    labels.all { layout(it)?.layoutInput?.style?.textAlign == TextAlign.End } &&
                        accepts("图形 4") && accepts("图形 5") && !accepts("图形 6")
                }
                await("only the active original should be heavier than the surrounding text") {
                    layout("图形 4")?.layoutInput?.style?.fontWeight == FontWeight.SemiBold &&
                        listOf("图形 3", "图形 5", "读音 4", "Shape 4").all {
                            layout(it)?.layoutInput?.style?.fontWeight == FontWeight.Normal
                        }
                }
                scenario.onActivity { preview = true }
                await("preview accepted a jump") { layout("图形 4") != null && !accepts("图形 4") }
                scenario.onActivity { time.longValue = 37_000L }
                await("break did not follow end alignment") {
                    layout("间奏")?.layoutInput?.style?.textAlign == TextAlign.End && layout("00:03") != null
                }
                await("instrumental break should have no emphasized lyric") {
                    listOf("图形 4", "图形 5").all { layout(it)?.layoutInput?.style?.fontWeight == FontWeight.Normal }
                }
                scenario.onActivity {
                    preview = false
                    settings = settings.copy(centered = true)
                    time.longValue = 16_000L
                }
                await("wheel should override straight centering") {
                    labels.all { layout(it)?.layoutInput?.style?.textAlign == TextAlign.End } &&
                        accepts("图形 4")
                }
                scenario.onActivity { settings = settings.copy(wheelOpening = "right") }
                await("right wheel should align originals and both captions to the left") {
                    labels.all { layout(it)?.layoutInput?.style?.textAlign == TextAlign.Start } &&
                        accepts("图形 4")
                }
                scenario.onActivity { settings = settings.copy(wheel = false) }
                await("straight mode lost its saved center alignment") {
                    labels.all { layout(it)?.layoutInput?.style?.textAlign == TextAlign.Center } &&
                        accepts("图形 4")
                }
                scenario.onActivity { visible = false }
                await("closing pane retained a jump") { layout("图形 4") != null && !accepts("图形 4") }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
