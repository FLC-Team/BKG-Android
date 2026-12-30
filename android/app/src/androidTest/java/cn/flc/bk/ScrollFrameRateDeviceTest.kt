package cn.flc.bk

import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Inspect the actual Compose view's vote independently of the panel's selected mode. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class ScrollFrameRateDeviceTest {
    @Test fun flingAndThumbReleaseWithoutOverwritingOtherRequests() {
        lateinit var view: View
        lateinit var rate: ScrollFrameRate
        val mounted = CountDownLatch(1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    view = LocalView.current
                    rate = remember { ScrollFrameRate(view, activity.window) }
                    DisposableEffect(rate) {
                        rate.enable()
                        mounted.countDown()
                        onDispose { rate.disable() }
                    }
                    Box(Modifier.fillMaxSize().nestedScroll(rate))
                }
            }
            assertTrue(mounted.await(5, TimeUnit.SECONDS))
            scenario.onActivity {
                assertTrue(view.requestedFrameRate.isNaN())
                rate.onPostScroll(Offset.Zero, Offset(0f, 10f), NestedScrollSource.UserInput)
                assertTrue(view.requestedFrameRate.isNaN())
                rate.onPostScroll(Offset(0f, -10f), Offset.Zero, NestedScrollSource.SideEffect)
                assertEquals(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH, view.requestedFrameRate)
                rate.moved()
            }
            SystemClock.sleep(300)
            scenario.onActivity {
                assertTrue(view.requestedFrameRate.isNaN())
                rate.moved()
                assertEquals(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH, view.requestedFrameRate)
                rate.disable()
                rate.moved()
                assertTrue(view.requestedFrameRate.isNaN())
                rate.enable()
                rate.moved()
                view.requestedFrameRate = 90f
                rate.disable()
                assertEquals(90f, view.requestedFrameRate)
                view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
            }
        }
    }
}
