package cn.flc.bk.lyrics

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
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
import cn.flc.bk.MainActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Measure the moving voice line against its stationary caption. Unequal LTR markers
 * distinguish the ends of the line. A single RTL token exposes clipping during a fill.
 */
@RunWith(AndroidJUnit4::class)
class LyricPanDeviceTest {
    private val translation = "合成译注"
    private val short = "短句"
    private val ink = LyricInk(Color.Black, Color(0xffff7800), Color.Cyan, Color.White, Color(0xff00ee88))
    private lateinit var view: View
    private var bounds = Rect.Zero
    private var geometry = ""
    private val owner get() = (view as RootForTest).semanticsOwner

    private fun SemanticsNode.find(label: String): SemanticsNode? {
        if (config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return this
        return children.firstNotNullOfOrNull { it.find(label) }
    }

    private fun checkLayout(text: String) {
        val spoken = checkNotNull(owner.rootSemanticsNode.find(text))
        assertEquals("当前句", spoken.config[SemanticsProperties.StateDescription])
        val original = checkNotNull(owner.unmergedRootSemanticsNode.find(text))
        val caption = checkNotNull(owner.unmergedRootSemanticsNode.find(translation))
        val results = mutableListOf<TextLayoutResult>()
        assertTrue(original.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results))
        val layout = results.single()
        geometry = "size=${layout.size} line=${layout.getLineLeft(0)}..${layout.getLineRight(0)} " +
            "paragraph=${layout.getParagraphDirection(0)} run=${layout.getBidiRunDirection(0)}"
        assertEquals(1, layout.lineCount)
        assertFalse(layout.layoutInput.softWrap)
        assertFalse(layout.isLineEllipsized(0))
        assertEquals(text.length, layout.getLineEnd(0))
        assertTrue("Original must exceed its viewport", layout.getLineRight(0) - layout.getLineLeft(0) > bounds.width)
        assertTrue("Caption gets its own line", caption.boundsInRoot.top >= original.boundsInRoot.bottom - 1f)
    }

    private data class Paint(
        val width: Int, val count: Int, val center: Int, val caption: Int,
        val accentRight: Int, val pendingLeft: Int, val captionPixels: Int
    ) {
        /** Find the boundary between solid ink on adjacent glyphs, ignoring antialiasing. */
        fun edgeNear(fraction: Float): Boolean {
            if (accentRight < 0 || pendingLeft >= width || accentRight >= pendingLeft) return false
            val edge = (accentRight + pendingLeft) * .5f / width
            return kotlin.math.abs(edge - fraction) <= .06f
        }
    }

    /** Read just the synthetic pane. No screenshot, application data or file is saved. */
    private fun paint(): Paint {
        val width = bounds.width.toInt()
        val height = bounds.height.toInt()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            view.draw(canvas)
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            var count = 0
            var sum = 0
            var caption = 0
            var accentRight = -1
            var pendingLeft = width
            var captionPixels = 1
            val bodyColor = ink.accent.toArgb()
            val pendingColor = ink.pending.toArgb()
            val captionColor = ink.translation.toArgb()
            for (i in pixels.indices) when (pixels[i]) {
                bodyColor -> {
                    count++
                    sum += i % width
                    accentRight = maxOf(accentRight, i % width)
                }
                pendingColor -> pendingLeft = minOf(pendingLeft, i % width)
                captionColor -> {
                    caption++
                    captionPixels = 31 * captionPixels + i
                }
            }
            return Paint(width, count, sum / maxOf(count, 1), caption, accentRight, pendingLeft, captionPixels)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun singleLineRevealsRightEdgeWithWordsOffAndRewindsWithoutMovingTheCaption() {
        checkPan("MMMM" + " ".repeat(104) + "III", emptyList())
    }

    @Test fun hidingHighlightStillFollowsFastWordsThenHoldsTheSameViewport() {
        val text = "MMMM" + " ".repeat(104) + "III"
        checkPan(text, listOf(LyricWord(0, 108, 1_000, 1_400),
            LyricWord(108, text.length, 3_400, 5_000)), highlight = false)
    }

    @Test fun partialRtlWordFillsFromTheRightBeyondTheUntranslatedViewport() {
        val text = "א".repeat(72)
        checkPan(text, listOf(LyricWord(0, text.length, 1_000, 5_000)))
    }

    @Test fun fastWordsHoldThePaintedEdgeAcrossRestAndScrub() {
        // Equal glyph advances. The first 70% of the line takes only 10% of its duration.
        val text = "M".repeat(100)
        val words = List(100) { i ->
            if (i < 70) LyricWord(i, i + 1, 1_000 + i * 400L / 70, 1_000 + (i + 1) * 400L / 70)
            else LyricWord(i, i + 1, 3_400 + (i - 70) * 1_600L / 30, 3_400 + (i - 69) * 1_600L / 30)
        }
        checkPan(text, words, fast = true)
    }

    private fun checkPan(text: String, words: List<LyricWord>, fast: Boolean = false, highlight: Boolean = words.isNotEmpty()) {
        val timeline = LyricTimeline(listOf(
            LyricLine(1_000, text, endMs = 5_000, translation = translation, words = words, krc = words.isNotEmpty()),
            LyricLine(5_000, short, endMs = 9_000)
        ))
        val loaded = LoadedLyrics(timeline, "pan-fixture", LyricSettings(size = 26, highlightWords = highlight, blurEnabled = false))
        val time = mutableLongStateOf(1_000L)
        var sample = 1_000L
        var reads = 0
        var lastRead = -1L
        val clock: () -> Long? = { reads++; lastRead = sample; sample }
        var preview by mutableStateOf(false)
        var playing by mutableStateOf(true)
        var width by mutableIntStateOf(248)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalLyricInk provides ink) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LyricList(loaded, time, { fail("Horizontal progress cannot seek") },
                                Modifier.requiredSize(width.dp, 312.dp).onGloballyPositioned { bounds = it.boundsInRoot() },
                                visible = true, animated = true, previewing = preview, onInteraction = {},
                                state = rememberLazyListState(), seekRevision = 0, mirrorWheel = false,
                                wordClock = if (playing) clock else null)
                        }
                    }
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun main(action: () -> Unit) {
            var result: Result<Unit>? = null
            instrumentation.runOnMainSync { result = runCatching(action) }
            checkNotNull(result).getOrThrow()
        }
        fun expect(label: String, matches: (Paint) -> Boolean): Paint {
            val deadline = SystemClock.uptimeMillis() + 5_000
            var last: Paint? = null
            do {
                var match: Paint? = null
                main {
                    if (!bounds.isEmpty && lastRead == sample) {
                        val frame = paint()
                        last = frame
                        if (frame.width == width && frame.caption > 0 && matches(frame)) match = frame
                    }
                }
                match?.let { return it }
                SystemClock.sleep(24)
            } while (SystemClock.uptimeMillis() < deadline)
            throw AssertionError("$label paint=$last reads=$reads sample=$lastRead/$sample time=${time.longValue} bounds=$bounds $geometry")
        }
        fun frames() {
            val done = CountDownLatch(1)
            main { view.postOnAnimation { view.postOnAnimation { view.postOnAnimation { done.countDown() } } } }
            assertTrue("View is not advancing", done.await(5, TimeUnit.SECONDS))
        }
        fun stopped(label: String) {
            frames()
            var count = 0
            main { count = reads }
            frames()
            main { assertEquals(label, count, reads) }
        }

        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                if (!highlight && words.isNotEmpty()) {
                    val head = expect("Start of unhighlighted voice") { it.count > 0 && it.center < it.width / 3 }
                    main { checkLayout(text); sample = 1_400L }
                    val rest = expect("Final marker is already in view before the silence") {
                        it.count > 0 && it.center > it.width * 2 / 3 && it.pendingLeft == it.width &&
                            it.captionPixels == head.captionPixels
                    }
                    main { sample = 3_000L }
                    frames()
                    expect("No movement through the silent gap") { it == rest }
                    return@use
                }
                if (fast) {
                    expect("Before fast markers") { it.count == 0 && it.pendingLeft < it.width }
                    frames()
                    main { checkLayout(text); sample = 1_200L }
                    // With the PC quarter-view margins the visible edge runs from about
                    // 25% to 75%. A line-time pan would show only filled ink at both points.
                    val middle = expect("35% filled: keep both colors visible") { it.edgeNear(.425f) }
                    main { sample = 1_400L }
                    val rest = expect("70% filled before the rest") {
                        it.edgeNear(.60f) && it.captionPixels == middle.captionPixels
                    }
                    main { sample = 3_000L }
                    frames()
                    expect("No drift between timed words") { it == rest }
                    main {
                        assertEquals(1_000L, time.longValue)
                        preview = true
                        time.longValue = 1_200L
                    }
                    stopped("Scrubbing must not sample the live clock")
                    expect("Scrub back to exactly the earlier glyphs and caption") { it == middle }
                    main { preview = false; time.longValue = sample }
                    expect("Cancelling the scrub restores the stationary edge") { it == rest }
                    return@use
                }
                if (words.isNotEmpty()) {
                    // The word spans the line, so the fraction filled in the translated
                    // viewport must also be 1/4, then 1/2, even for a single timed token.
                    expect("Before the first RTL glyph") { it.count == 0 }
                    main { checkLayout(text); sample = 2_000L }
                    val quarter = expect("Right quarter of RTL word") { it.count > 0 && it.center > it.width * 2 / 3 }
                    main { sample = 3_000L }
                    expect("Right half of RTL word") {
                        it.count > quarter.count && it.center in (it.width / 2) until quarter.center
                    }
                    return@use
                }
                val head = expect("Left marker") { it.count > 0 && it.center < it.width / 3 }
                main { checkLayout(text); sample = 3_000L }
                expect("Gap between markers") { it.count == 0 && it.caption == head.caption }
                main { sample = 4_990L }
                expect("Right marker") {
                    it.count in 1 until head.count && it.center > it.width * 2 / 3 && it.caption == head.caption
                }
                main {
                    assertEquals(1_000L, time.longValue)
                    checkLayout(text)
                    width = 456
                }
                expect("After resizing at the right edge") { it.count > 0 && it.center > it.width * 2 / 3 }
                main { checkLayout(text); preview = true }
                stopped("Drag preview uses the published time, not the decoder")
                expect("Preview back at the left edge") { it.count == head.count && it.center < it.width / 3 }
                main { preview = false; playing = false; time.longValue = 4_990L }
                stopped("Paused long line")
                expect("Paused at the right edge") { it.count > 0 && it.center > it.width * 2 / 3 }
                main { time.longValue = 5_000L; sample = 5_000L; playing = true }
                stopped("A short line with highlighting off must not request a frame clock")
                main {
                    val current = checkNotNull(owner.rootSemanticsNode.find(short))
                    assertEquals("当前句", current.config[SemanticsProperties.StateDescription])
                }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
        }
    }
}
