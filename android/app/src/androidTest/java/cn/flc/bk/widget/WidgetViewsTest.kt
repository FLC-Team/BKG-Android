package cn.flc.bk.widget

import android.appwidget.AppWidgetManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.R
import cn.flc.bk.player.Track
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WidgetViewsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val sample = Track("test", "一段用于测量长标题的合成测试文本", "示例")

    /** Inflate via the platform's RemoteViews path at the launcher's declared minimum size. */
    private fun checkWidget(
        scale: Float, song: Track?, playing: Boolean, size: WidgetSize = WidgetSize.COMPACT, rtl: Boolean = false
    ) {
        val context = instrumentation.targetContext.createConfigurationContext(Configuration().apply {
            fontScale = scale
        })
        val views = WidgetViews(context, song, playing, null, song?.let { "synthetic" }).build(size)
        val root = views.apply(context, FrameLayout(context)) as ViewGroup
        if (rtl) root.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val density = context.resources.displayMetrics.density
        fun exact(dp: Int) = MeasureSpec.makeMeasureSpec((dp * density).roundToInt(), MeasureSpec.EXACTLY)
        root.measure(exact(size.width), exact(size.height))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        val controls = root.findViewById<View>(R.id.widget_controls)
        val artist = root.findViewById<TextView>(R.id.widget_artist)
        val title = root.findViewById<TextView>(R.id.widget_title)
        val host = Rect(0, 0, root.width, root.height)
        fun bounds(view: View) = Rect(0, 0, view.width, view.height).also {
            root.offsetDescendantRectToMyCoords(view, it)
            assertTrue("$size $scale ${view.id} $it in $host", !it.isEmpty && host.contains(it))
        }
        val titleArea = bounds(title)
        assertTrue(root.hasOnClickListeners())
        if (song == null) {
            assertEquals(View.GONE, controls.visibility)
            assertEquals(context.getString(R.string.widget_open), artist.text.toString())
            return
        }
        assertEquals(View.VISIBLE, controls.visibility)
        val showArtist = scale <= if (size == WidgetSize.LARGE) 1.5f else 1.2f
        assertEquals(if (showArtist) View.VISIBLE else View.GONE, artist.visibility)
        val row = bounds(controls)
        assertFalse(Rect.intersects(titleArea, row))
        if (showArtist) assertFalse(Rect.intersects(bounds(artist), row))
        val targets = mutableListOf<Rect>()
        for (id in listOf(R.id.widget_previous, R.id.widget_toggle, R.id.widget_next)) {
            val button = root.findViewById<View>(id)
            assertTrue(button.hasOnClickListeners())
            assertEquals(View.VISIBLE, button.visibility)
            val area = bounds(button)
            assertTrue(row.contains(area))
            assertTrue(targets.none { Rect.intersects(it, area) })
            targets += area
            assertTrue(button.width >= density * 48 - 1 && button.height >= density * 48 - 1)
        }
        assertEquals(song.title, title.text.toString())
        val action = if (playing) R.string.widget_pause else R.string.widget_play
        assertEquals(context.getString(action), root.findViewById<View>(R.id.widget_toggle).contentDescription)
    }

    @Test fun interruptedSessionCanCancelAutomaticResumeInBothSizes() = instrumentation.runOnMainSync {
        val context = instrumentation.targetContext
        for (size in WidgetSize.entries) {
            val root = WidgetViews(context, sample, true, null, "active", interrupted = true)
                .build(size).apply(context, FrameLayout(context))
            assertEquals("取消自动恢复", root.findViewById<View>(R.id.widget_toggle).contentDescription)
            assertEquals(context.getString(R.string.widget_interrupted),
                root.findViewById<TextView>(R.id.widget_artist).text)
        }
    }

    @Test fun idleSurfaceIsAnAppShortcut() = instrumentation.runOnMainSync {
        checkWidget(1f, null, false)
    }

    @Test fun controlsFitDefaultAndLargeText() = instrumentation.runOnMainSync {
        checkWidget(1f, sample, true)
        checkWidget(2f, sample, false)
    }

    @Test fun extendedWidgetPreservesControlsAtTheSizeBoundary() = instrumentation.runOnMainSync {
        checkWidget(1f, sample, false, WidgetSize.LARGE)
        checkWidget(2f, sample, true, WidgetSize.LARGE)
        checkWidget(1f, null, false, WidgetSize.LARGE)
    }

    @Test fun narrowWidgetRetainsThreeSeparateTargets() = instrumentation.runOnMainSync {
        checkWidget(1f, sample, true, WidgetSize.NARROW)
        checkWidget(1.2f, sample, true, WidgetSize.NARROW, rtl = true)
        checkWidget(2f, sample, false, WidgetSize.NARROW)
        checkWidget(2f, null, false, WidgetSize.NARROW, rtl = true)
    }

    @Test fun legacyCopiesChooseTheirOwnLayoutsAcrossRotation() = instrumentation.runOnMainSync {
        val app = instrumentation.targetContext
        val binding = WidgetViews(app, sample, true, null, "synthetic")
        val pair = binding.legacy(Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 270)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 400)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 96)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 152)
        }.widgetSizes())
        val missing = binding.legacy(Bundle().widgetSizes())
        for (orientation in listOf(Configuration.ORIENTATION_PORTRAIT, Configuration.ORIENTATION_LANDSCAPE)) {
            val host = app.createConfigurationContext(Configuration().also { it.orientation = orientation })
            val density = host.resources.displayMetrics.density
            val art = if (orientation == Configuration.ORIENTATION_PORTRAIT) 76 else 58
            for ((views, expected) in listOf(pair to art, missing to 40)) {
                val root = views.apply(host, FrameLayout(host))
                assertEquals((expected * density).roundToInt(), root.findViewById<View>(R.id.widget_art).layoutParams.width)
                assertTrue(root.findViewById<View>(R.id.widget_toggle).hasOnClickListeners())
            }
        }
    }

    @Test fun untrustedLabelsAndIdleStateCannotExposePrivateText() = instrumentation.runOnMainSync {
        val context = instrumentation.targetContext
        for (size in WidgetSize.entries) {
            for (name in listOf("/storage/test/file", "content://provider/example", "token=example", "a".repeat(513))) {
                val song = sample.copy(title = name, artist = name, uri = "content://example/document/1")
                val root = WidgetViews(context, song, false, null, "test").build(size).apply(context, FrameLayout(context))
                assertEquals(context.getString(R.string.widget_name), root.findViewById<TextView>(R.id.widget_title).text)
                assertEquals(context.getString(R.string.widget_local), root.findViewById<TextView>(R.id.widget_artist).text)
            }
            val idle = WidgetViews(context, sample, false, null, null).build(size).apply(context, FrameLayout(context))
            assertEquals(context.getString(R.string.widget_open), idle.findViewById<TextView>(R.id.widget_artist).text)
            assertEquals(context.getString(R.string.widget_name), idle.findViewById<TextView>(R.id.widget_title).text)
        }
    }
}
