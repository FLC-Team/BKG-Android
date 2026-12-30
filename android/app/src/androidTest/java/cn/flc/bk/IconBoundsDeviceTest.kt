package cn.flc.bk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.IconButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Test actual Compose slots independently of the artwork's 24-unit source grid. */
@RunWith(AndroidJUnit4::class)
class IconBoundsDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scale = 6

    @Test fun compactVectorAndResourceIconsKeepFullButtonTargetsWithLargeText() {
        val vector = CompletableDeferred<IntSize>()
        val resource = CompletableDeferred<IntSize>()
        val button = CompletableDeferred<IntSize>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(2f, 2f),
                    LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Row {
                        IconButton({}, Modifier.onSizeChanged { button.complete(it) }) {
                            PageIcon(SettingsGroup.Lyrics.icon, "歌词", Modifier.onSizeChanged { vector.complete(it) })
                        }
                        IconButton({}) {
                            PageIcon(painterResource(R.drawable.bk_music), "音乐",
                                Modifier.onSizeChanged { resource.complete(it) })
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                runBlocking {
                    withTimeout(5000) {
                        assertEquals(IntSize(36, 36), vector.await())
                        assertEquals(IntSize(36, 36), resource.await())
                        val target = button.await()
                        assertTrue(target.toString(), target.width >= 96 && target.height >= 96)
                        assertTrue(SettingsGroup.Lyrics.icon.autoMirror)
                    }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
        }
    }

    private fun contour(asset: Int): Rect {
        val drawable = checkNotNull(context.getDrawable(asset))
        val slot = context.resources.displayMetrics.density * 24f
        assertEquals(slot, drawable.intrinsicWidth.toFloat(), 1f)
        assertEquals(slot, drawable.intrinsicHeight.toFloat(), 1f)
        val side = 24 * scale
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val bounds = Rect()
        try {
            drawable.setBounds(0, 0, side, side)
            drawable.draw(Canvas(bitmap))
            for (y in 0 until side) for (x in 0 until side) {
                if (bitmap.getPixel(x, y) ushr 24 >= 128) bounds.union(x, y, x + 1, y + 1)
            }
        } finally {
            bitmap.recycle()
        }
        assertTrue("Unpainted or clipped icon $asset $bounds",
            !bounds.isEmpty && bounds.left > 0 && bounds.top > 0 && bounds.right < side && bounds.bottom < side)
        return bounds
    }

    @Test fun transportControlsKeepTheSameVisibleHeightAcrossPlaybackStates() {
        val play = contour(R.drawable.bk_play)
        val pause = contour(R.drawable.bk_pause)
        val next = contour(R.drawable.bk_next)
        val previous = contour(R.drawable.bk_previous)
        val heights = listOf(play, pause, next, previous).map { it.height() }
        assertTrue(heights.toString(), heights.all { it in 19 * scale..21 * scale })
        assertTrue(heights.toString(), heights.max() - heights.min() <= scale)
        assertEquals(previous.width(), next.width())
        assertEquals(previous.height(), next.height())
        assertTrue(abs(play.exactCenterY() - pause.exactCenterY()) <= 1f)
    }

    @Test fun navigationAndListActionsKeepMatchingInsets() {
        val actions = listOf(R.drawable.bk_sidebar_home, R.drawable.bk_profile, R.drawable.bk_music,
            R.drawable.bk_locate, R.drawable.bk_top, R.drawable.bk_playlist, R.drawable.bk_repeat_all,
            R.drawable.bk_repeat_one, R.drawable.bk_shuffle)
        for (asset in actions) {
            val box = contour(asset)
            val label = context.resources.getResourceEntryName(asset)
            assertTrue("$label $box", box.width() in 18 * scale..21 * scale && box.height() in 17 * scale..21 * scale)
            assertTrue("$label $box", abs(box.exactCenterX() - 12 * scale) <= scale &&
                abs(box.exactCenterY() - 12 * scale) <= scale)
        }
        assertTrue(contour(R.drawable.bk_down).width() in 17 * scale..19 * scale)
    }
}
