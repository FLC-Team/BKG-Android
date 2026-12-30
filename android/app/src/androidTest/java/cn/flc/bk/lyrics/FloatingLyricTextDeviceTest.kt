package cn.flc.bk.lyrics

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.player.PlaybackState
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise a real Android text layout in isolation. No overlay permission or audio is needed. */
@RunWith(AndroidJUnit4::class)
class FloatingLyricTextDeviceTest {
    /** Exercise the parent transform as Android would, including the child's scrollY.
     * Opaque interior pixels identify the brush without relying on font edge smoothing.
     */
    private class Sample {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        val options = FloatingOptions(size = 24, activeColor = "#ffda41", textColor = "#37e6ff",
            translationColor = "#fea3ef")
        val ink get() = options.ink
        val label = FloatingLyricText(context).apply { setPadding(5, 2, 7, 3) }
        private val parent = FrameLayout(context).apply {
            addView(label, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        fun show(text: String, caption: String = "", rtl: Boolean = false,
                 effects: FloatingEffects = FloatingEffects(), alignment: String = "follow") {
            label.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            val line = LyricLine(0, text, words = listOf(LyricWord(0, text.length, 0, 1_000)),
                translation = caption, krc = true)
            label.showLine(line, LyricSettings(font = "mono"),
                options.copy(effects = effects, alignment = alignment))
        }

        fun layout(columns: Float = 12f, short: Boolean = false) {
            val width = (columns * label.paint.measureText("H")).roundToInt() + 12
            val height = if (short) (.85f * label.textSize).roundToInt() else context.resources.displayMetrics.heightPixels
            parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
            parent.layout(0, 0, width, parent.measuredHeight)
        }

        fun paint(token: LyricWord?, fraction: Float): IntArray {
            return paintFrame { label.fill(token, fraction) }
        }

        fun paintFrame(update: () -> Unit): IntArray {
            val layout = label.layout
            val text = label.text
            update()
            val bitmap = Bitmap.createBitmap(parent.width, parent.height, Bitmap.Config.ARGB_8888)
            try {
                parent.draw(Canvas(bitmap))
                assertSame(layout, label.layout)
                assertSame(text, label.text)
                assertFalse(label.isLayoutRequested)
                return IntArray(bitmap.width * bitmap.height).also {
                    bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                }
            } finally {
                bitmap.recycle()
            }
        }

        fun horizontal(pixels: IntArray, color: Int): IntRange {
            val width = parent.width
            var first = width
            var last = -1
            for (i in pixels.indices) if (pixels[i] == color) {
                first = minOf(first, i % width)
                last = maxOf(last, i % width)
            }
            assertTrue("Missing ink ${color.toUInt().toString(16)} in ${label.visibleLines}", first <= last)
            return first..last
        }
    }

    @Test fun halfOfATimedPhrasePaintsOneOfTwoUnequalGlyphsAndRewindsExactly() = runBlocking(Dispatchers.Main) {
        val raw = parseLyrics("[1000,2000]<0,1000,0>i<1000,1000,0>W")
        val line = LyricDisplay(raw).render("original").lines.single()
        assertEquals(listOf(LyricWord(0, 1, 1_000, 2_000), LyricWord(1, 2, 2_000, 3_000)), line.words)
        val sample = Sample()
        sample.label.showLine(line, LyricSettings(), sample.options)
        sample.layout()
        fun at(ms: Long): IntArray {
            val token = checkNotNull(line.wordAt(ms))
            return sample.paint(token, token.progress(ms))
        }
        val halfway = at(2_000)
        val active = sample.horizontal(halfway, sample.ink.active)
        val waiting = sample.horizontal(halfway, sample.ink.pending)
        assertTrue(active.last < waiting.first)
        assertTrue("First letter must be narrower than W", active.last - active.first < waiting.last - waiting.first)
        assertFalse(at(3_000).contains(sample.ink.pending))
        assertArrayEquals(halfway, at(2_000))
        assertFalse(at(1_000).contains(sample.ink.active))
    }

    /** Drive the actual floating collector and view through a format change. A forced
     * word preference cannot create a new timing mark or hold the previous line's fill.
     */
    @Test fun onlyKrcMarksDriveTheFloatingBrushEvenInForcedWordMode() = runBlocking(Dispatchers.Main) {
        val source = parseLyrics("[1000,3000]<0,3000,0>MMMM\n[00:05]HHHH\n" +
            "[00:09]HH<00:10>HH<00:13>\n[14000,3000]MMMM\n[18000,3000]<800,500,0>MM<0,500,0>MM")
        assertTrue(source.lines[2].hasSourceWords)
        val timeline = LyricDisplay(source).render("original")
        val phrase = LyricWord(0, 4, 1_000, 4_000)
        assertEquals(listOf(phrase), timeline.lines.first().words)
        val sample = Sample()
        val options = sample.options.copy(karaoke = "word", second = "off")
        val document = LoadedLyrics(timeline, "fixture", LyricSettings(highlightWords = false))
        val playback = MutableStateFlow(PlaybackState(positionMs = 2_500L, sessionActive = true, playbackTurn = 1))
        val paints = Channel<Pair<LyricWord?, Float>>(1)
        var shown = FloatingFrame(-1)
        val observer = launch {
            document.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                options = options, nextFrame = { error("An untimed or paused line requested a decoder frame") },
                fill = { word, fraction ->
                    sample.label.fill(word, fraction)
                    check(paints.trySend(word to fraction).isSuccess)
                }
            ) { frame, _ ->
                shown = frame
                sample.label.showLine(timeline.lines[frame.index], LyricSettings(), options)
                sample.label.follow(frame.anchor)
            }
        }
        try {
            suspend fun paint(row: Int, word: LyricWord?, fraction: Float): IntArray {
                val recorded = withTimeout(3_000) { paints.receive() }
                assertEquals(FloatingFrame(row, 0), shown)
                assertEquals(word, recorded.first)
                assertEquals(fraction, recorded.second, 0f)
                sample.layout()
                return sample.paintFrame {}
            }
            val partial = paint(0, phrase, .5f)
            assertTrue(sample.ink.active in partial && sample.ink.pending in partial)
            for ((i, time) in listOf(7_000L, 11_000L, 15_500L, 19_500L).withIndex()) {
                playback.value = playback.value.copy(positionMs = time, playing = true, playWhenReady = true)
                val solid = paint(i + 1, null, 1f)
                assertTrue(sample.ink.active in solid && sample.ink.pending !in solid)
            }
            playback.value = PlaybackState(positionMs = 2_500L, sessionActive = true, playbackTurn = 1, seekRevision = 1)
            assertArrayEquals(partial, paint(0, phrase, .5f))
        } finally {
            observer.cancelAndJoin()
            paints.close()
        }
    }

    @Test fun aHeldWordContinuesAfterTheNextOneFinishesAndRewinds() = runBlocking(Dispatchers.Main) {
        val line = LyricLine(1000, "MMM  MMM", words = listOf(
            LyricWord(0, 3, 1000, 2000), LyricWord(5, 8, 1400, 1600)
        ), krc = true)
        val timing = OverlappingWords(line.words)
        val sample = Sample()
        sample.label.showLine(line, LyricSettings(font = "mono"), sample.options)
        sample.layout()
        fun at(ms: Long) = sample.paintFrame {
            sample.label.fillOverlaps(timing, line.wordAt(ms), ms)
        }
        val held = at(1700)
        val active = sample.horizontal(held, sample.ink.active)
        val pending = sample.horizontal(held, sample.ink.pending)
        assertTrue(active.first < pending.first && pending.last < (active.first + active.last) / 2)
        assertFalse(at(2000).contains(sample.ink.pending))
        assertArrayEquals(held, at(1700))
        assertFalse(at(1000).contains(sample.ink.active))
    }

    @Test fun strokeStaysBehindTheWordAndItsCaptionAndCanBeDisabled() = runBlocking(Dispatchers.Main) {
        val sample = Sample()
        val label = sample.label
        fun render(stroke: Int, rtl: Boolean): IntArray {
            sample.show("HHHH", "MMM", rtl = rtl, effects = FloatingEffects(strokeWidth = stroke))
            sample.layout()
            return sample.paint(null, 0f)
        }
        for (rtl in listOf(false, true)) {
            val plain = render(0, rtl)
            val outlined = render(200, rtl)
            assertEquals(plain.size, outlined.size)
            assertEquals(0..1, label.visibleLines)
            val top = (label.height - label.compoundPaddingTop - label.compoundPaddingBottom -
                label.layout.height) / 2 + label.compoundPaddingTop
            val split = (top + label.layout.getLineTop(1)) * label.width
            val token = LyricWord(0, 4, 0, 500)
            val partial = sample.paint(token, .55f)
            val whole = sample.paint(null, 1f)
            for (row in listOf(0 until split, split until plain.size)) {
                var count = 0
                for (i in row) {
                    if (plain[i] != Color.TRANSPARENT || outlined[i] == Color.TRANSPARENT) continue
                    assertEquals(0, outlined[i] and 0xffffff)
                    assertTrue(Color.alpha(outlined[i]) in 1..230)
                    assertEquals(outlined[i], partial[i])
                    assertEquals(outlined[i], whole[i])
                    count++
                }
                assertTrue("No visible stroke outside the glyphs", count > 0)
            }
            assertTrue(sample.ink.active in partial && sample.ink.pending in partial)
            assertTrue(sample.ink.secondary in partial)
            assertArrayEquals(plain, render(0, rtl))
        }
    }

    @Test fun shadowMaskUsesOneTintAndKeepsTheArtworkAndBlurIndependentOfFill() =
        runBlocking(Dispatchers.Main) {
            val sample = Sample()
            val label = sample.label
            val base = FloatingEffects(strokeWidth = 0, shadowEnabled = true, shadowColor = "#ff0000",
                shadowDepth = 20, shadowDirection = 0, shadowOpacity = 100, shadowRadius = 0)
            fun render(effects: FloatingEffects): IntArray {
                sample.show("HHH", "MMM", effects = effects)
                sample.layout(14f)
                return sample.paint(null, 0f)
            }
            val right = render(base)
            val offset = sample.horizontal(right, Color.RED)
            assertTrue(offset.last > sample.horizontal(right, sample.ink.pending).last)
            val layout = label.layout
            label.setCoverAccent(0x0000ff00)
            assertFalse(label.isLayoutRequested)
            val changed = sample.paint(null, 0f)
            assertEquals(offset, sample.horizontal(changed, Color.GREEN))
            assertFalse(Color.RED in changed)
            assertSame(layout, label.layout)
            label.setCoverAccent(null)
            assertArrayEquals(right, sample.paint(null, 0f))
            sample.layout(19f)
            val wider = sample.paint(null, 0f)
            assertTrue(sample.horizontal(wider, Color.RED).last > offset.last)
            val left = render(base.copy(shadowDirection = 180))
            assertTrue(sample.horizontal(left, Color.RED).first < sample.horizontal(left, sample.ink.pending).first)
            label.setCoverAccent(Color.GREEN)
            val custom = base.copy(shadowColorMode = "custom")
            assertArrayEquals(right, render(custom))
            val half = render(custom.copy(shadowOpacity = 50))
            val moving = sample.paint(LyricWord(0, 3, 0, 500), .5f)
            for (i in right.indices) if (right[i] == Color.RED) {
                assertTrue(Color.alpha(half[i]) in 127..128)
                assertEquals(half[i], moving[i])
            }
            val soft = render(custom.copy(shadowRadius = 4))
            assertTrue("A soft shadow must extend beyond the hard silhouette", right.indices.any {
                right[it] == Color.TRANSPARENT && Color.alpha(soft[it]) in 1..240 &&
                    Color.red(soft[it]) > 180 && Color.green(soft[it]) == 0 && Color.blue(soft[it]) == 0
            })
            assertArrayEquals(render(base.copy(shadowEnabled = false)), render(custom.copy(shadowOpacity = 0)))
        }

    @Test fun shortEdgeAlignedTextKeepsBothShadowDirectionsAndOriginalPadding() =
        runBlocking(Dispatchers.Main) {
            val sample = Sample()
            val label = sample.label
            val density = label.resources.displayMetrics.density
            val options = FloatingEffects(shadowEnabled = true, shadowDepth = 30, shadowColor = "#ff0000",
                shadowOpacity = 100, shadowRadius = 0)
            for (right in listOf(true, false)) {
                val alignment = if (right) "end" else "start"
                val effects = options.copy(shadowDirection = if (right) 0 else 180)
                // Match the bar's asymmetric padding, then the preview's symmetric padding.
                for (panel in listOf(false, true)) {
                    val start = ((if (panel) 12 else 6) * density).roundToInt()
                    val end = if (panel) start else 0
                    label.setPaddingRelative(start, 0, end, 0)
                    sample.show("i", effects = effects, alignment = alignment)
                    sample.layout()
                    val size = label.textSize
                    val pixels = sample.paint(null, 0f)
                    val text = sample.horizontal(pixels, sample.ink.pending)
                    val shadow = sample.horizontal(pixels, Color.RED)
                    val offset = if (right) shadow.first - text.first else text.last - shadow.last
                    assertEquals(30f * density, offset.toFloat(), 2f * density)
                    assertTrue(text.first >= start && text.last < label.width - end)
                    assertEquals(0..0, label.visibleLines)
                    label.requestLayout()
                    sample.layout()
                    assertArrayEquals(pixels, sample.paint(null, 0f))
                    sample.show("i", effects = effects.copy(shadowOpacity = 0), alignment = alignment)
                    sample.layout()
                    assertEquals(size, label.textSize, 0f)
                    assertEquals(start, label.compoundPaddingLeft)
                    assertEquals(end, label.compoundPaddingRight)
                    assertFalse(Color.RED in sample.paint(null, 0f))
                }
            }
        }

    @Test fun scaledPagesNeverKeepAShadowFromThePreviousPage() = runBlocking(Dispatchers.Main) {
        val sample = Sample()
        val label = sample.label
        sample.show("H\nHHHHHH\nH", effects = FloatingEffects(shadowEnabled = true, shadowColor = "#ff0000",
            shadowDepth = 18, shadowDirection = 0, shadowOpacity = 100, shadowRadius = 0))
        sample.layout(columns = 16f, short = true)
        val first = sample.paint(null, 0f)
        assertEquals(0..0, label.visibleLines)
        assertTrue(label.performClick())
        val wide = sample.paint(null, 0f)
        assertEquals(1..1, label.visibleLines)
        assertTrue(label.performClick())
        val last = sample.paint(null, 0f)
        assertEquals(2..2, label.visibleLines)
        val edge = sample.horizontal(wide, Color.RED).last
        assertTrue(edge > sample.horizontal(first, Color.RED).last)
        assertTrue(edge > sample.horizontal(last, Color.RED).last)
        assertTrue(label.performClick())
        assertArrayEquals(first, sample.paint(null, 0f))
    }

    @Test fun realGlyphsKeepTheSungPrefixAndClearBothLinesWithoutLeavingAFrame() = runBlocking(Dispatchers.Main) {
        val sample = Sample()
        val ink = sample.ink
        sample.show("HHHHHHHH", "MMMM")
        sample.layout()
        val token = LyricWord(2, 6, 0, 500)
        val waiting = sample.paint(null, 0f)
        val prefix = sample.paint(token, 0f)
        val half = sample.paint(token, .5f)
        val end = sample.paint(token, 1f)
        val whole = sample.paint(null, 1f)
        val sequence = listOf(waiting, prefix, half, end, whole)
        assertFalse(ink.active in waiting)
        assertFalse(ink.pending in whole)
        val caption = waiting.indices.filter { waiting[it] == ink.secondary }
        assertTrue(caption.isNotEmpty())
        for ((a, b) in sequence.zipWithNext()) {
            assertTrue(a.count { it == ink.active } < b.count { it == ink.active })
            assertTrue(a.count { it == ink.pending } > b.count { it == ink.pending })
            assertEquals(caption, b.indices.filter { b[it] == ink.secondary })
        }
        assertTrue(sample.horizontal(half, ink.active).last <= sample.horizontal(half, ink.pending).first)
        assertArrayEquals(half, sample.paint(token, .5f))
        assertArrayEquals(waiting, sample.paint(token.copy(until = 12), 1f))

        sample.label.clearLine()
        sample.layout()
        assertTrue(sample.label.text.isEmpty())
        assertTrue(sample.paint(null, 0f).all { it == Color.TRANSPARENT })
        assertTrue(sample.paint(token, .8f).all { it == Color.TRANSPARENT })
    }

    @Test fun rtlAndMixedDirectionRunsStartAtTheReadingEdge() = runBlocking(Dispatchers.Main) {
        val sample = Sample()
        val ink = sample.ink
        sample.show("שששששש", rtl = true)
        sample.layout()
        val token = LyricWord(0, 6, 0, 400)
        val middle = sample.paint(token, .5f)
        assertTrue(sample.horizontal(middle, ink.pending).last <= sample.horizontal(middle, ink.active).first)
        sample.show("HHשששש")
        sample.layout()
        val mixed = sample.paint(token, .65f)
        val accent = sample.horizontal(mixed, ink.active)
        val pending = sample.horizontal(mixed, ink.pending)
        assertTrue(accent.first < pending.first && pending.last < accent.last)
    }

    @Test fun crossingSoftWrapsAndScaledPagesUsesLayoutWidthsAndRespectsManualPaging() =
        runBlocking(Dispatchers.Main) {
            val sample = Sample()
            val ink = sample.ink
            val label = sample.label
            sample.show("H".repeat(10))
            sample.layout(columns = 6.25f)
            val rows = label.layout
            assertEquals(2, rows.lineCount)
            val first = rows.getLineWidth(0)
            val second = rows.getLineWidth(1)
            val part = sample.paint(LyricWord(0, 10, 0, 600), (first + second * .5f) / (first + second))
            val split = rows.getLineTop(1) + label.compoundPaddingTop +
                (label.height - rows.height - label.compoundPaddingTop - label.compoundPaddingBottom) / 2
            val upper = part.take(split * label.width)
            val lower = part.drop(split * label.width)
            assertTrue(ink.active in upper && ink.pending !in upper)
            assertTrue(ink.active in lower && ink.pending in lower)

            val text = List(8) { "HHHH" }.joinToString("\n")
            sample.show(text)
            val token = LyricWord(0, text.length, 0, 1_000)
            label.fill(token, .5625f) // first fill can arrive before the view is measured
            sample.layout(short = true)
            assertTrue(label.layout.getLineBottom(0) > label.height)
            assertEquals(4..4, label.visibleLines)
            val scaled = sample.paint(token, .5625f)
            assertTrue(sample.horizontal(scaled, ink.active).last <= sample.horizontal(scaled, ink.pending).first)
            sample.paint(token, .0625f)
            assertEquals(0..0, label.visibleLines)
            assertTrue(label.performClick())
            assertEquals(1..1, label.visibleLines)
            val ahead = sample.paint(token, 0f)
            assertTrue(ink.pending in ahead && ink.active !in ahead)
            assertArrayEquals(ahead, sample.paint(token, .0625f))
            val behind = sample.paint(token, 1f)
            assertTrue(ink.active in behind && ink.pending !in behind)
            assertEquals(1..1, label.visibleLines)
            // Update the off-page cursor without redrawing. Tapping onto that page
            // must expose the latest brush even without a subsequent clock sample.
            label.fill(token, .3125f)
            assertTrue(label.performClick())
            assertEquals(2..2, label.visibleLines)
            val exposed = sample.paint(token, .3125f)
            assertTrue(ink.active in exposed && ink.pending in exposed)
            val reversed = sample.paint(token, .0625f)
            assertTrue(ink.pending in reversed && ink.active !in reversed)
            assertArrayEquals(reversed, sample.paint(null, 0f))
        }

    @Test fun visibleOnlyWhileAttachedWithAVisibleWindowAndAncestors() {
        lateinit var label: FloatingLyricText
        lateinit var parent: FrameLayout
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                label = FloatingLyricText(activity).apply { text = "示例" }
                assertFalse(label.displayed.value)
                parent = FrameLayout(activity).apply { addView(label) }
                activity.setContentView(parent)
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertTrue(label.displayed.value)
                    parent.visibility = View.INVISIBLE
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertFalse(label.displayed.value)
                    parent.visibility = View.VISIBLE
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertTrue(label.displayed.value)
                    parent.removeView(label)
                    assertFalse(label.displayed.value)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    @Test fun realMixedSizeRowsPageWithoutGapsClippedEdgesOrWindowResizing() = runBlocking(Dispatchers.Main) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val label = FloatingLyricText(context)
        val width = (144 * context.resources.displayMetrics.density).toInt()
        label.setPadding(3, 5, 4, 7)
        val parent = FrameLayout(context).apply {
            addView(label, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val line = LyricLine(0, "甲乙丙\n丁戊己\n庚辛壬",
            translation = "副行甲乙".repeat(9), reading = "Example 01")
        label.showLine(line, LyricSettings(reading = true, translation = true))
        fun measure(cap: Int) {
            parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST))
            parent.layout(0, 0, width, parent.measuredHeight)
        }
        measure(context.resources.displayMetrics.heightPixels)
        val caption = label.layout.getLineForOffset(line.text.length + 1)
        val padding = label.compoundPaddingTop + label.compoundPaddingBottom
        // Give the control exactly half of the next caption. It must move the entire row to the next page.
        val half = (label.layout.getLineTop(caption) + label.layout.getLineBottom(caption)) / 2
        measure(half + padding)
        val rows = label.layout
        val height = label.height
        val available = height - padding
        assertTrue(label.visibleLines.last < caption)
        val joined = StringBuilder()
        var next = 0
        while (next < rows.lineCount) {
            val page = label.visibleLines
            assertEquals(next, page.first)
            assertTrue(page.count() in 1..4)
            assertEquals(height, label.height)
            val top = rows.getLineTop(page.first)
            val bottom = rows.getLineBottom(page.last)
            assertEquals(top, label.scrollY)
            assertTrue(bottom - top <= available)
            joined.append(rows.text, rows.getLineStart(page.first), rows.getLineEnd(page.last))

            // A real parent applies the child's scroll offset. Check the page, including the final short page.
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                parent.draw(Canvas(bitmap))
                val pixels = IntArray(width * height)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                val firstPixel = pixels.indexOfFirst { (it ushr 24) != 0 }
                val lastPixel = pixels.indexOfLast { (it ushr 24) != 0 }
                val inset = label.compoundPaddingTop + (available - (bottom - top)) / 2
                assertTrue("Empty page $page", firstPixel >= 0)
                assertTrue("Previous row leaked into $page", firstPixel / width >= inset)
                assertTrue("Next row leaked into $page", lastPixel / width < inset + bottom - top)
            } finally {
                bitmap.recycle()
            }
            next = page.last + 1
            label.performClick()
        }
        assertEquals(label.text.toString(), joined.toString())
        assertEquals(0, label.visibleLines.first)
        assertEquals(0, label.scrollY)
    }

    @Test fun narrowViewPagesLongTextAndResetsOnTheNextLine() = runBlocking(Dispatchers.Main) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val label = FloatingLyricText(context)
        val width = (108 * context.resources.displayMetrics.density).toInt()
        label.layoutParams = ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        fun layout() {
            label.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            label.layout(0, 0, width, label.measuredHeight)
        }
        val line = LyricLine(1000, "方块甲乙".repeat(18), translation = "示例", reading = "test")
        label.showLine(line, LyricSettings(reading = true))
        layout()
        assertEquals(line.text + "\ntest\n示例", label.text.toString())
        assertTrue(label.layout.height > label.height)
        assertNull(label.ellipsize)
        assertEquals(0, label.scrollY)
        val initial = label.visibleLines
        label.follow(label.layout.getLineStart(initial.last))
        assertEquals(initial, label.visibleLines)
        assertEquals(0, label.scrollY)
        label.follow(line.text.lastIndex)
        assertTrue(label.scrollY > 0)
        assertTrue(label.layout.getLineForOffset(line.text.lastIndex) in label.visibleLines)
        label.follow(0)
        assertEquals(0, label.scrollY)
        assertTrue(label.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
        val manual = label.scrollY
        assertTrue(manual > 0)
        label.follow(line.text.lastIndex)
        assertEquals(manual, label.scrollY)
        label.showLine(line.copy(text = "短句"), LyricSettings(translation = false, centered = false))
        layout()
        assertEquals("短句", label.text.toString())
        assertEquals(0, label.scrollY)
        assertEquals(Gravity.START, label.gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK)
        val aligned = LyricSettings(centered = false, alignEnd = true)
        label.showLine(line, aligned)
        assertEquals(Gravity.END, label.gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK)
        label.showLine(line, aligned, FloatingOptions(alignment = "center"))
        assertEquals(Gravity.CENTER_HORIZONTAL, label.gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK)
    }
}
