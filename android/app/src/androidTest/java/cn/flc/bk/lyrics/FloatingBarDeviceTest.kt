package cn.flc.bk.lyrics

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.NotificationArtwork
import cn.flc.bk.RestoreResult
import cn.flc.bk.jpeg
import cn.flc.bk.player.Track
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real transparent Android views with isolated preferences. No overlay grant or music. */
@RunWith(AndroidJUnit4::class)
class FloatingBarDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun shadowUsesTheBoundedNotificationSampleAndFallsBackForMissingOrNeutralArt() = runBlocking {
        val song = Track("sample", "颜色测试")
        val owner = Any()
        val effects = FloatingEffects(shadowEnabled = true, shadowColor = "#18283a", shadowOpacity = 100)
        val image = Bitmap.createBitmap(192, 128, Bitmap.Config.ARGB_8888)
        try {
            suspend fun sample(color: Int): Int? {
                image.eraseColor(color)
                val thumb = NotificationArtwork(owner, song, 0, checkNotNull(image.jpeg(112 * 1024)))
                return thumb.sample(context)
            }
            val blue = checkNotNull(sample(0xff116bdd.toInt()))
            val tinted = effects.glyphStyle(1f, blue).shadowArgb
            assertEquals(blue, tinted and 0xffffff)
            assertTrue(tinted and 255 > 200 && (tinted shr 16 and 255) < 32)
            assertEquals(0xff18283a.toInt(), effects.copy(shadowColorMode = "custom").glyphStyle(1f, blue).shadowArgb)
            val gray = sample(0xff444444.toInt())
            assertNull(gray)
            assertEquals(0xff18283a.toInt(), effects.glyphStyle(1f, gray).shadowArgb)
            assertNull(NotificationArtwork(owner, song, 0, byteArrayOf()).sample(context))
        } finally {
            image.recycle()
        }
    }

    @Test fun transparentWindowContainsOnlyLyricsAndFitsShortText() = runBlocking(Dispatchers.Main) {
        val bar = FloatingBar(context)
        val density = context.resources.displayMetrics.density
        val width = (214 * density).roundToInt()
        fun layout() {
            bar.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            bar.layout(0, 0, bar.measuredWidth, bar.measuredHeight)
        }
        assertEquals(1, bar.childCount)
        assertSame(bar.line, bar.getChildAt(0))
        assertNull(bar.background)
        assertNull(bar.line.background)
        assertNull(bar.foreground)
        assertNull(bar.line.contentDescription)
        assertFalse(bar.isClickable)
        bar.line.showLine(LyricLine(0, "甲"), LyricSettings())
        layout()
        assertEquals("甲", bar.line.text.toString())
        assertTrue(bar.width in (48 * density).roundToInt() until width)
        assertTrue(bar.line.height >= (48 * density).roundToInt())
        val image = Bitmap.createBitmap(bar.width, bar.height, Bitmap.Config.ARGB_8888)
        try {
            bar.draw(Canvas(image))
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            assertTrue("Expected visible glyph", pixels.any { Color.alpha(it) > 0 })
            assertTrue("No backplate", pixels.count { Color.alpha(it) == 0 } > pixels.size / 2)
            for (i in pixels.indices step image.width) assertEquals(Color.TRANSPARENT, pixels[i])
        } finally {
            image.recycle()
        }
        bar.line.showLine(LyricLine(0, "测试".repeat(100)), LyricSettings(), FloatingOptions(30))
        layout()
        assertTrue(bar.width in 1..width)
        val first = bar.line.visibleLines
        assertTrue(bar.line.performClick())
        assertTrue(bar.line.visibleLines.first > first.last)
        assertEquals(1, bar.childCount)
        assertNull(bar.background)
    }

    @Test fun timedFillStaysOnPrimaryTextWithoutChangingLayoutOrCaptions() = runBlocking(Dispatchers.Main) {
        val label = FloatingBar(context).line
        val line = parseLyrics("[0,20]<0,10,0>甲<10,10,0>乙").lines.single()
            .copy(translation = "副行", reading = "example")
        val settings = LyricSettings(reading = true)
        label.showLine(line, settings, FloatingOptions(24, "next"), "丙丁")
        assertEquals("甲乙\n丙丁", label.text.toString())
        val sp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 24f, context.resources.displayMetrics)
        assertEquals(sp, label.textSize, .1f)
        label.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        label.layout(0, 0, 300, label.measuredHeight)
        val layout = label.layout
        val text = label.text as Spanned
        fun marks() = text.getSpans(0, line.text.length, ForegroundColorSpan::class.java)
        assertEquals(0, marks().size)
        val token = line.words.last()
        repeat(61) { label.fill(token, it / 60f) }
        assertEquals(0, marks().size)
        assertFalse(label.isLayoutRequested)
        assertSame(text, label.text)
        assertSame(layout, label.layout)
        label.fill(LyricWord(0, 4, 20, 30), 1f)
        assertEquals(0, marks().size)
        assertEquals(1, text.getSpans(3, text.length, ForegroundColorSpan::class.java).size)
        label.fill(line.words.first(), .5f)
        label.fill(null, 0f)
        assertEquals(0, marks().size)
        label.showLine(line, settings, FloatingOptions(14, "off"), "丙丁")
        assertEquals("甲乙", label.text.toString())
        label.showLine(line, settings, FloatingOptions())
        assertEquals("甲乙\nexample\n副行", label.text.toString())
        label.clearLine()
        assertTrue(label.text.isEmpty())
    }

    @Test fun emptyLyricsNeverExposeAMetadataFallbackOrLeakOldWords() = runBlocking(Dispatchers.Main) {
        val view = FloatingBar(context).line
        val line = parseLyrics("[0,40]<0,20,0>甲<20,20,0>乙").lines.single().copy(translation = "译注")
        val settings = LyricSettings()
        val style = FloatingOptions(21, "auto", "end", "mint")
        view.showLine(line, settings, style, "次行")
        assertEquals("甲乙\n译注", view.text.toString())
        assertEquals(android.view.Gravity.END, view.gravity and android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK)
        view.showLine(line, settings.copy(translation = false), style, "次行")
        assertEquals("甲乙\n次行", view.text.toString())
        view.fill(line.words.first(), .5f)
        val marked = view.text as Spanned
        assertTrue(marked.getSpans(0, 1, ForegroundColorSpan::class.java).isEmpty())
        assertEquals(style.ink.pending, view.currentTextColor)
        assertEquals(style.ink.secondary, marked.getSpans(3, 5, ForegroundColorSpan::class.java).single().foregroundColor)
        view.showLine(line.copy(text = "   "), settings, style, "旧次行")
        assertTrue(view.text.isEmpty())
        assertTrue(view.visibleLines.isEmpty())
        view.fill(line.words.first(), 1f)
        assertTrue(view.text.isEmpty())
        view.showLine(LyricLine(10, "丙丁"), settings, style)
        assertEquals("丙丁", view.text.toString())
        view.clearLine()
        assertTrue(view.text.isEmpty())
    }

    @Test fun invalidSettingsFallBackAndSavingTouchesOnlyPortableFields() = runBlocking {
        val name = "test-floating-${System.nanoTime()}"
        val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "lyrics" && mode == Context.MODE_PRIVATE)
                return preferences
            }
        }
        try {
            assertTrue(preferences.edit().putInt("size", 28)
                .putBoolean("floatingSongOnly", true).putInt("floatingSize", -1).putString("floatingSecond", "unknown").commit())
            assertEquals(FloatingOptions(), isolated.floatingOptions())
            assertTrue(preferences.edit().putString("floatingSize", "bad")
                .putInt("floatingSecond", -1).putString("floatingHidePaused", "true")
                .putString("floatingTransitionEnabled", "false").putInt("floatingTransitionBlur", 0)
                .putString("floatingEfficientMode", "true")
                .putInt("floatingPalette", 1).putString("floatingAlignment", "invalid").commit())
            assertEquals(FloatingOptions(), isolated.floatingOptions())
            assertTrue(preferences.edit().putInt("floatingStrokeWidth", 201)
                .putInt("floatingShadowEnabled", 1).putString("floatingShadowColorMode", "remote")
                .putString("floatingShadowColor", "#FFF").putLong("floatingShadowDepth", 6)
                .putInt("floatingShadowDirection", -1).putInt("floatingShadowOpacity", 101)
                .putInt("floatingShadowRadius", 27).commit())
            assertEquals(FloatingEffects(shadowRadius = 27), isolated.floatingOptions().effects)
            val selection = FloatingOptions(30, "auto", "end", "rose", true, true,
                "word", "#ffee33", "#f3f4f5", "#eeffff",
                FloatingEffects(0, true, "custom", "#071d42", 30, 360, 0, 40),
                transitionEnabled = false, transitionBlur = false, efficientMode = true)
            assertEquals(RestoreResult.SAVED, isolated.saveFloatingOptions(selection))
            assertEquals(selection, isolated.floatingOptions())
            assertEquals(mapOf("size" to 28, "floatingSize" to 30, "floatingSecond" to "auto",
                "floatingAlignment" to "end", "floatingPalette" to "rose",
                "floatingHidePaused" to true, "floatingHideInside" to true, "floatingKaraoke" to "word",
                "floatingActiveColor" to "#ffee33", "floatingTextColor" to "#f3f4f5",
                "floatingTranslationColor" to "#eeffff", "floatingStrokeWidth" to 0,
                "floatingShadowEnabled" to true, "floatingShadowColorMode" to "custom",
                "floatingShadowColor" to "#071d42", "floatingShadowDepth" to 30,
                "floatingShadowDirection" to 360, "floatingShadowOpacity" to 0,
                "floatingShadowRadius" to 40, "floatingTransitionEnabled" to false,
                "floatingTransitionBlur" to false, "floatingEfficientMode" to true), preferences.all)
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
