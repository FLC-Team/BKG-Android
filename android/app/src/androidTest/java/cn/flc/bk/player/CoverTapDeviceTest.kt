package cn.flc.bk.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.AppPalette
import cn.flc.bk.MainActivity
import cn.flc.bk.palette
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Press the real cover on a static synthetic record. Preview suppresses lyric lookups. */
@RunWith(AndroidJUnit4::class)
class CoverTapDeviceTest {
    private fun SemanticsNode.action(label: String): SemanticsNode? =
        if (config.getOrNull(SemanticsActions.OnClick)?.label == label) this
        else children.firstNotNullOfOrNull { it.action(label) }

    @Test fun pressLeavesTheArtworkUntintedAndReleaseOpensLyrics() {
        val song = Track("cover-fixture", "合成曲目")
        val paused = PlaybackState(listOf(song), currentIndex = 0)
        val runner = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        var host: View? = null
        val launch = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 390f, constraints.maxHeight / 720f)
                    CompositionLocalProvider(LocalDensity provides Density(density), LocalPlayerPreview provides true) {
                        AppPalette(palette(false), 1f) {
                            Box(Modifier.size(390.dp, 720.dp)) {
                                NowPlaying(paused, song, false, {}, {}, {}, {}, {})
                            }
                        }
                    }
                }
            }
        }
        fun await(label: String): Offset {
            val until = SystemClock.uptimeMillis() + 5000
            do {
                var point: Offset? = null
                runner.runOnMainSync {
                    if (host?.hasWindowFocus() == true) {
                        val root = (host as RootForTest).semanticsOwner.rootSemanticsNode
                        root.action(label)?.boundsInRoot?.takeUnless { it.isEmpty }?.let {
                            // Sample solid vinyl between the grooves and the outer edge.
                            point = Offset(it.left + it.width * .14f, it.center.y)
                        }
                    }
                }
                point?.let { return it }
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < until)
            error("Missing action: $label")
        }
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        monitor.addLifecycleCallback(launch)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                val point = await("查看歌词")
                val view = checkNotNull(host)
                val down = SystemClock.uptimeMillis()
                fun send(action: Int) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
                    try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                fun sample(): Int {
                    pixel.eraseColor(0)
                    val canvas = Canvas(pixel)
                    canvas.translate(-point.x, -point.y)
                    view.draw(canvas)
                    return pixel.getPixel(0, 0)
                }
                var original = 0
                runner.runOnMainSync { original = sample(); send(MotionEvent.ACTION_DOWN) }
                assertTrue("Expected opaque vinyl", original ushr 24 == 255 && (original and 255) < 120)
                repeat(3) {
                    SystemClock.sleep(85)
                    var pressed = 0
                    runner.runOnMainSync { pressed = sample() }
                    assertEquals("Cover press must not paint a ripple", original, pressed)
                }
                runner.runOnMainSync { send(MotionEvent.ACTION_UP) }
                await("返回封面")
            }
        } finally {
            monitor.removeLifecycleCallback(launch)
            pixel.recycle()
        }
    }
}
