package cn.flc.bk.lyrics

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The real attached view uses the hardware path. Also exercise the fallback Canvas
 * at a deterministic start frame without reading anything outside this test label.
 */
@RunWith(AndroidJUnit4::class)
class FloatingLineMotionDeviceTest {
    @Test fun promotionKeepsOnlyOneInteractiveLineAndCancelsOnEveryVisibilityBoundary() {
        val options = FloatingOptions(second = "next", alignment = "center", size = 20)
        val settings = LyricSettings()
        val before = LyricLine(1000, "一行较长的示例")
        val after = LyricLine(3000, "乙")
        lateinit var text: FloatingLyricText
        lateinit var parent: FrameLayout
        val runner = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                text = FloatingLyricText(activity)
                text.showLine(before, settings, options, after.text)
                parent = FrameLayout(activity).apply {
                    addView(text, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }
                activity.setContentView(parent)
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(message: String, check: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 4_000
                    do {
                        var ready = false
                        scenario.onActivity { ready = text.displayed.value && !text.isLayoutRequested && check() }
                        if (ready) return
                        SystemClock.sleep(12)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail(message)
                }
                await("initial rows") { text.visibleLines.count() == 2 }
                var previous = 0
                scenario.onActivity {
                    previous = text.width
                    text.showLine(after, settings, options, "丙", transition = true)
                    assertTrue(text.changingLine)
                    assertEquals("乙\n丙", text.text.toString())
                    assertEquals(1, parent.childCount)
                    assertNull(text.background)
                    // Until the animation completes the wider outgoing row must still fit.
                    parent.measure(View.MeasureSpec.makeMeasureSpec(parent.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(parent.height, View.MeasureSpec.EXACTLY))
                    parent.layout(parent.left, parent.top, parent.right, parent.bottom)
                    assertTrue(text.width >= previous)
                    val frame = Bitmap.createBitmap(text.width, text.height, Bitmap.Config.ARGB_8888)
                    try {
                        text.draw(Canvas(frame))
                        val pixels = IntArray(frame.width * frame.height)
                        frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
                        assertTrue(pixels.any { it == options.ink.active })
                        assertTrue(pixels.any { it == 0 })
                    } finally {
                        frame.recycle()
                    }
                }
                await("no release after normal playback") { !text.changingLine && text.width < previous }
                scenario.onActivity {
                    text.showLine(before, settings, options, after.text, transition = true)
                    assertTrue(text.changingLine)
                    text.performClick()
                    assertFalse(text.changingLine)
                }
                await("manual action") { text.visibleLines.count() == 2 }
                scenario.onActivity {
                    text.showLine(after, settings, options.copy(efficientMode = true), transition = true)
                    assertFalse(text.changingLine)
                }
                await("efficient") { true }
                scenario.onActivity {
                    text.showLine(before, settings, options.copy(transitionEnabled = false), transition = true)
                    assertFalse(text.changingLine)
                }
                await("static") { true }
                scenario.onActivity {
                    text.showLine(after, settings, options.copy(transitionBlur = false), transition = true)
                    assertTrue(text.changingLine)
                    parent.visibility = View.INVISIBLE
                }
                runner.waitForIdleSync()
                scenario.onActivity {
                    assertFalse(text.changingLine)
                    parent.visibility = View.VISIBLE
                }
                await("visible") { true }
                scenario.onActivity {
                    text.showLine(before, settings, options, transition = true)
                    assertTrue(text.changingLine)
                    text.clearLine()
                    assertFalse(text.changingLine)
                    assertEquals("", text.text.toString())
                    text.showLine(after, settings, options, transition = true)
                    assertFalse(text.changingLine)
                }
                await("populated") { true }
                scenario.onActivity {
                    text.showLine(before, settings, options, transition = true)
                    assertTrue(text.changingLine)
                    parent.removeView(text)
                    assertFalse(text.changingLine)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
