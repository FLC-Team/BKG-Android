package cn.flc.bk.lyrics

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only a synthetic text pane is rendered. Change the simulated decoder on the UI thread
 * without touching Compose state or the 100 ms sample and observe the actual text paint.
 */
@RunWith(AndroidJUnit4::class)
class LyricWordClockDeviceTest {
    private val ink = LyricInk(Color.Black, Color(0xffffa720), Color(0xff36ddee), Color.White, Color.Gray)
    private lateinit var view: View
    private var bounds = Rect.Zero

    /** Use the same source parser and display policy as the full player. */
    private fun fullScreen(text: String): LyricTimeline = runBlocking {
        LyricDisplay(parseLyrics(text), fullScreen = true)
            .render("original", showProfanity = true)
    }

    /** Synthetic KRC checked with the PC reader. Exercise the installed native library
     * and UniFFI in a build made with desktop protocol configuration, without a network.
     */
    @Test fun desktopKrcContainerKeepsAllOriginalBoundaries() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("desktopKrc") == "true")
        val sample = Base64.getDecoder().decode(
            "a3JjMTjb6rkReV8JfIcDGf5ai4zKcVVFbuJFcWIGuZj/577YcJNQxy1GxvblBuMc+uVb2Tt5BKTNr0cq3bsdILreY2Q0S43pk2t5Rz4UIsA="
        )
        val (digest, text) = readLyricFile(sample.inputStream())
        assertEquals(lyricDigest(sample), digest)
        assertEquals("[offset:100]\r\n[1200,3600]<50,81,0>AB<982,1750>甲乙<3290,110,0>末", text)
        val line = fullScreen(text).lines.single()
        assertTrue(line.hasKrcTiming)
        assertEquals("AB甲乙末", line.text)
        assertEquals(listOf(LyricWord(0, 2, 1150, 1231), LyricWord(2, 4, 2082, 3832),
            LyricWord(4, 5, 4390, 4500)), line.words)
        assertNull(uniffi.bk_core.readKrcDocument(sample.copyOf(sample.size - 1)))
    }

    @Test fun aShortTokenPaintsBetweenTicksAndOnlyWhileVisible() {
        val timed = fullScreen("[1000,1000]<20,50,0>MMMM").lines.single()
        assertEquals(listOf(LyricWord(0, 4, 1_020, 1_070)), timed.words)
        val rows = listOf(timed) + List(24) { LyricLine(3_000 + it * 2_000L, "示例 $it") }
        var loaded by mutableStateOf(LoadedLyrics(LyricTimeline(rows), "fixture", LyricSettings(size = 30)))
        val time = mutableLongStateOf(1_000L)
        var sample: Long? = 1_000L
        var reads = 0
        var compositions = 0
        var lastRead: Long? = null
        val clock: () -> Long? = { reads++; lastRead = sample; sample }
        var running by mutableStateOf(true)
        var visible by mutableStateOf(true)
        var motion by mutableStateOf(true)
        var preview by mutableStateOf(false)
        var seek by mutableLongStateOf(0L)
        var turn by mutableIntStateOf(1)
        lateinit var list: LazyListState
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                list = rememberLazyListState()
                val owner = turn
                val jump = remember(owner) { { _: Long -> fail("Unexpected seek on turn $owner") } }
                CompositionLocalProvider(LocalLyricInk provides ink,
                    LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LyricList(loaded, time, jump,
                                Modifier.requiredSize(280.dp, 266.dp).onGloballyPositioned { bounds = it.boundsInRoot() },
                                visible, motion, preview, {}, list, seek, mirrorWheel = false,
                                wordClock = if (running) clock else null)
                            SideEffect { compositions++ }
                        }
                    }
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun change(block: () -> Unit) = scenario.onActivity { block() }
                fun expect(accent: Boolean, pending: Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 5_000
                    var actual: Pair<Boolean, Boolean>? = null
                    do {
                        change { if (!bounds.isEmpty && reads > 0) actual = colors() }
                        if (actual == (accent to pending)) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail("Expected accent=$accent pending=$pending, got $actual after $reads samples. " +
                        "Last=$lastRead coarse=${time.longValue} visible=$visible playing=$running " +
                        "preview=$preview motion=$motion turn=$turn seek=$seek")
                }
                fun frames() {
                    val done = CountDownLatch(1)
                    change {
                        view.postOnAnimation {
                            view.postOnAnimation { view.postOnAnimation { done.countDown() } }
                        }
                    }
                    assertTrue("No view frames", done.await(5, TimeUnit.SECONDS))
                }
                fun stopped(label: String, block: () -> Unit) {
                    change(block)
                    frames()
                    var last = -1
                    change { last = reads }
                    frames()
                    change { assertEquals(label, last, reads) }
                }

                expect(accent = false, pending = true)
                val initial = compositions
                change { sample = 1_045L }
                expect(accent = true, pending = true)
                change { sample = 1_080L }
                expect(accent = true, pending = false)
                change {
                    assertEquals(1_000L, time.longValue)
                    assertEquals(initial, compositions)
                }
                stopped("leaving the pane") { visible = false; sample = 1_025L }
                expect(accent = true, pending = false)
                change { visible = true; sample = 1_045L }
                expect(accent = true, pending = true)
                stopped("pause") { running = false; time.longValue = 1_000L }
                expect(accent = false, pending = true)
                stopped("drag preview") { running = true; preview = true; time.longValue = 1_045L }
                expect(accent = true, pending = true)
                change { sample = 1_080L; time.longValue = 1_000L; preview = false }
                expect(accent = true, pending = false)
                change { sample = null; turn++ }
                expect(accent = false, pending = true)
                change { sample = 1_045L }
                expect(accent = true, pending = true)
                change { sample = null; seek++ }
                expect(accent = false, pending = true)
                stopped("reduced motion") { motion = false }
                expect(accent = true, pending = false)
                change { sample = 1_045L; motion = true }
                expect(accent = true, pending = true)
                stopped("offscreen line") { list.dispatchRawDelta(list.layoutInfo.viewportSize.height * 4f) }
                change {
                    assertTrue(list.layoutInfo.visibleItemsInfo.none { it.key == 0 })
                    seek++
                }
                expect(accent = true, pending = true)
                stopped("completed token") { time.longValue = 1_100L }
                expect(accent = true, pending = false)

                // The line itself now begins after the last published tick. No word was
                // active at 1,000, and the first token will already be complete at 1,100.
                stopped("distant first line") {
                    loaded = loaded.copy(timeline = LyricTimeline(listOf(timed.copy(startMs = 1_020)) + rows.drop(1)))
                    time.longValue = 800L
                    sample = 800L
                }
                change { time.longValue = 1_000L; sample = 1_000L }
                expect(accent = false, pending = false)
                change { sample = 1_045L }
                expect(accent = true, pending = true)
                stopped("exit before the next tick") { visible = false; sample = 1_000L }
                expect(accent = true, pending = true)
                change { visible = true; sample = 1_080L }
                expect(accent = true, pending = false)
                change { assertEquals(1_000L, time.longValue) }
                stopped("pause before the first token") { running = false }
                expect(accent = false, pending = false)

                // Both surfaces keep plain LRC, enhanced LRC and invalid KRC solid.
                val lrc = "[00:01]MMMM\n[00:05]DDDD"
                val plain = parseLyrics(lrc)
                val floating = runBlocking {
                    LyricDisplay(plain).render("original", showProfanity = true)
                }
                assertTrue(plain.lines.first().words.isEmpty())
                assertTrue(floating.lines.first().words.isEmpty())
                fun show(display: LyricTimeline) {
                    change {
                        loaded = loaded.copy(timeline = display)
                        time.longValue = 3_000L
                        seek++
                    }
                    frames()
                }
                val untimed = fullScreen(lrc)
                assertTrue(untimed.lines.first().words.isEmpty())
                show(untimed)
                expect(accent = true, pending = false)
                val enhanced = "[00:01]MM<00:02>MM<00:05>\n[00:05]DDDD"
                assertTrue(parseLyrics(enhanced).lines.first().hasSourceWords)
                show(fullScreen(enhanced))
                expect(accent = true, pending = false)
                show(fullScreen("[1000,4000]MMMM\n[5000,1000]DDDD"))
                expect(accent = true, pending = false)
                show(fullScreen("[1000,4000]<800,500,0>MM<0,500,0>MM\n[5000,1000]DDDD"))
                expect(accent = true, pending = false)

                // At the same playhead a real KRC rest holds only the first token lit.
                val display = fullScreen("[1000,4000]<0,200,0>MM<3200,800,0>MM\n[5000,1000]DDDD")
                assertEquals(listOf(LyricWord(0, 2, 1_000, 1_200), LyricWord(2, 4, 4_200, 5_000)),
                    display.lines.first().words)
                show(display)
                expect(accent = true, pending = true)
                change { loaded = loaded.copy(settings = loaded.settings.copy(highlightWords = false)) }
                expect(accent = true, pending = false)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    /** Three adjacent starts fit before the next 100 ms publication. Only the decoder
     * changes between them. A preview can rewind without seeking or losing that sample.
     */
    @Test fun decoderCrossesThreeFastLinesWithinOneTickAndPreviewCanRewind() =
        checkRapidLines(highlight = true)

    @Test fun wholeLineModeAlsoFollowsEveryDecoderOnsetAndPreview() =
        checkRapidLines(highlight = false)

    private fun checkRapidLines(highlight: Boolean) {
        val labels = listOf("AAAA", "MMMM", "HHHH")
        val rows = labels.mapIndexed { index, text -> "[${1_000 + index * 30},30]<0,30,0>$text" }
        val loaded = LoadedLyrics(fullScreen(rows.joinToString("\n")), "rapid",
            LyricSettings(size = 18, spacing = 0, highlightWords = highlight, blurEnabled = false))
        val time = mutableLongStateOf(900L)
        var sample = 999L
        var lastRead = -1L
        var preview by mutableStateOf(false)
        val clock: () -> Long? = { lastRead = sample; sample }
        val onSeek: (Long) -> Unit = { fail("Preview must not seek") }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                CompositionLocalProvider(LocalLyricInk provides ink,
                    LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LyricList(loaded, time, onSeek,
                                Modifier.requiredSize(280.dp, 316.dp).onGloballyPositioned { bounds = it.boundsInRoot() },
                                visible = true, animated = true, previewing = preview, onInteraction = {},
                                state = rememberLazyListState(), seekRevision = 0L, mirrorWheel = false,
                                wordClock = clock)
                        }
                    }
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun collect(node: SemanticsNode, active: MutableList<String>) {
                    val config = node.config
                    if (config.getOrNull(SemanticsProperties.StateDescription) == "当前句") {
                        config.getOrNull(SemanticsProperties.Text)?.forEach { active.add(it.text) }
                    }
                    node.children.forEach { collect(it, active) }
                }
                fun expect(index: Int) {
                    val deadline = SystemClock.uptimeMillis() + 5_000
                    var actual = emptyList<String>()
                    var inkPair: Pair<Boolean, Boolean>? = null
                    do {
                        var ready = false
                        scenario.onActivity {
                            if (bounds.isEmpty || !preview && lastRead != sample) return@onActivity
                            val root = (view as RootForTest).semanticsOwner.rootSemanticsNode
                            actual = mutableListOf<String>().also { collect(root, it) }
                            if (actual == listOf(labels[index])) {
                                inkPair = colors()
                                ready = inkPair == (true to highlight)
                            }
                        }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail("Expected ${labels[index]} active with highlight=$highlight, got $actual ink=$inkPair " +
                        "sample=$sample lastRead=$lastRead coarse=${time.longValue} preview=$preview")
                }
                val opening = SystemClock.uptimeMillis() + 5_000
                var before = false
                while (!before && SystemClock.uptimeMillis() < opening) {
                    scenario.onActivity {
                        if (bounds.isEmpty || lastRead != sample) return@onActivity
                        val active = mutableListOf<String>()
                        collect((view as RootForTest).semanticsOwner.rootSemanticsNode, active)
                        before = active.isEmpty()
                    }
                    if (!before) SystemClock.sleep(16)
                }
                assertTrue("Waiting before the first onset cannot highlight it early", before)
                scenario.onActivity { sample = 1_015L }
                expect(0)
                assertEquals(900L, time.longValue)
                scenario.onActivity { time.longValue = 1_000L }
                expect(0)
                scenario.onActivity { sample = 1_045L }
                expect(1)
                scenario.onActivity { sample = 1_075L }
                expect(2)
                assertEquals(1_000L, time.longValue)
                scenario.onActivity { preview = true; time.longValue = 1_045L }
                expect(1)
                scenario.onActivity { time.longValue = 1_015L }
                expect(0)
                scenario.onActivity { preview = false; time.longValue = 1_000L; lastRead = -1L }
                expect(2)
                assertEquals(1_000L, time.longValue)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    /** Equal-width markers with a gap put one timed word on each side of the pane.
     * Neither a whole-line color check nor a fully painted prefix can distinguish the overlap.
     */
    @Test fun overlappingWordsFinishIndependentlyAndRewindDuringPreview() {
        val timeline = fullScreen("[1000,1000]<0,1000,0>MMM <400,200,0> MMM")
        assertEquals(listOf(LyricWord(0, 4, 1_000, 2_000), LyricWord(4, 8, 1_400, 1_600)),
            timeline.lines.single().words)
        checkOverlap(timeline)
    }

    @Test fun heldKrcRowKeepsPaintingAfterTheNextRowFinishes() {
        checkOverlap(fullScreen("[1000,2800]<0,2800,0>MMMMMMMM\n[1400,200]<0,200,0>HHHH"))
    }

    private fun checkOverlap(timeline: LyricTimeline) {
        val loaded = LoadedLyrics(timeline, "overlap",
            LyricSettings(size = 26, centered = true, highlightWords = true, blurEnabled = false))
        // Start after the second word ends. The decoder must still be sampled for the first.
        val time = mutableLongStateOf(1_700L)
        var sample = 1_700L
        var lastRead = -1L
        var preview by mutableStateOf(false)
        val clock: () -> Long? = { lastRead = sample; sample }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                CompositionLocalProvider(LocalLyricInk provides ink,
                    LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LyricList(loaded, time, { fail("Preview must not seek") },
                                Modifier.requiredSize(280.dp, 266.dp).onGloballyPositioned { bounds = it.boundsInRoot() },
                                visible = true, animated = true, previewing = preview, onInteraction = {},
                                state = rememberLazyListState(), seekRevision = 0L, mirrorWheel = false,
                                wordClock = clock)
                        }
                    }
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                if (timeline.lines.size == 2) {
                    fun expectFirstRow(fraction: Float) {
                        val deadline = SystemClock.uptimeMillis() + 5_000
                        var actual = -1f
                        do {
                            scenario.onActivity {
                                if (!bounds.isEmpty && (preview || lastRead == sample)) {
                                    actual = heldFraction(timeline.lines.first().text, timeline.lines.last().text)
                                }
                            }
                            if (kotlin.math.abs(actual - fraction) < .1f) return
                            SystemClock.sleep(25)
                        } while (SystemClock.uptimeMillis() < deadline)
                        fail("Expected first row fill=$fraction, got $actual, sample=$sample last=$lastRead preview=$preview")
                    }
                    expectFirstRow(.25f)
                    scenario.onActivity { sample = 3_100L }
                    expectFirstRow(.75f)
                    assertEquals(1_700L, time.longValue)
                    scenario.onActivity { preview = true }
                    expectFirstRow(.25f)
                    scenario.onActivity { preview = false }
                    expectFirstRow(.75f)
                    return@use
                }
                val filled = setOf(ink.accent.toArgb())
                val waiting = setOf(ink.pending.toArgb())
                val partial = filled + waiting
                fun expect(left: Set<Int>, right: Set<Int>) {
                    val expected = listOf(left, right)
                    val deadline = SystemClock.uptimeMillis() + 5_000
                    var actual: List<Set<Int>>? = null
                    do {
                        scenario.onActivity {
                            if (!bounds.isEmpty && lastRead == sample) actual = inspect { pixels, width ->
                                val halves = listOf(mutableSetOf<Int>(), mutableSetOf<Int>())
                                for (i in pixels.indices) {
                                    val color = pixels[i]
                                    if (color in partial) halves[if (i % width < width / 2) 0 else 1].add(color)
                                }
                                halves
                            }
                        }
                        if (actual == expected) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail("Expected $expected, got $actual, sample=$sample last=$lastRead " +
                        "coarse=${time.longValue} preview=$preview")
                }
                expect(partial, filled)
                scenario.onActivity { sample = 2_050L }
                expect(filled, filled)
                assertEquals(1_700L, time.longValue)
                scenario.onActivity { preview = true; time.longValue = 1_500L }
                expect(partial, partial)
                scenario.onActivity { time.longValue = 1_200L }
                expect(partial, waiting)
                scenario.onActivity { preview = false; time.longValue = 1_700L; sample = 1_700L }
                expect(partial, filled)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    /** The older voice is dimmed. Classify orange and cyan by channel contrast within
     * its own row while ensuring the newer voice alone remains the navigation target.
     */
    private fun heldFraction(held: String, current: String): Float {
        fun SemanticsNode.find(text: String): SemanticsNode? {
            if (config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return this
            return children.firstNotNullOfOrNull { it.find(text) }
        }
        val root = (view as RootForTest).semanticsOwner.rootSemanticsNode
        val row = root.find(held) ?: return -1f
        if (row.config.getOrNull(SemanticsProperties.StateDescription) == "当前句" ||
            root.find(current)?.config?.getOrNull(SemanticsProperties.StateDescription) != "当前句") return -1f
        val area = row.boundsInRoot
        return inspect { pixels, width ->
            val top = (area.top - bounds.top).toInt().coerceIn(0, pixels.size / width)
            val bottom = (area.bottom - bounds.top).toInt().coerceIn(0, pixels.size / width)
            var orange = 0
            var cyan = 0
            for (i in top * width until bottom * width) {
                val difference = (pixels[i] ushr 16 and 255) - (pixels[i] and 255)
                if (difference > 60) orange++ else if (difference < -60) cyan++
            }
            if (orange + cyan < 20) -1f else orange.toFloat() / (orange + cyan)
        }
    }

    private fun colors(): Pair<Boolean, Boolean> = inspect { pixels, _ ->
        (ink.accent.toArgb() in pixels) to (ink.pending.toArgb() in pixels)
    }

    /** Inspect only the synthetic pane in memory. No screen capture or image files. */
    private fun <T> inspect(read: (IntArray, Int) -> T): T {
        val bitmap = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            view.draw(canvas)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return read(pixels, bitmap.width)
        } finally {
            bitmap.recycle()
        }
    }
}
