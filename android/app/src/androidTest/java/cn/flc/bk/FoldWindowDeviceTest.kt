package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise real Compose subcomposition and moves. The fold rectangles are synthetic. */
@RunWith(AndroidJUnit4::class)
class FoldWindowDeviceTest {
    @Test fun preservesOneDetailWhileChangingPostureAndAvoidsTheHinge() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        var folds by mutableStateOf(emptyList<FoldBarrier>())
        val viewport = AtomicReference<IntRect>()
        val primary = AtomicReference<IntRect>()
        val detail = AtomicReference<IntRect>()
        val starts = AtomicInteger()
        fun report(target: AtomicReference<IntRect>) = Modifier.fillMaxSize().onGloballyPositioned {
            target.set(IntRect(it.positionInWindow().round(), it.size))
        }
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    val details = remember {
                        movableContentOf {
                            remember { starts.incrementAndGet() }
                            Box(report(detail))
                        }
                    }
                    val resources = activity.resources.displayMetrics
                    val scale = minOf(resources.widthPixels / 700f, resources.heightPixels / 600f)
                    CompositionLocalProvider(LocalDensity provides Density(scale)) {
                        Box(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 18.dp)) {
                            FoldWindow(folds, report(viewport), secondary = { details() }) { separated, _, _ ->
                                Box(report(primary))
                                if (!separated) details()
                            }
                        }
                    }
                }
            }
        }
        fun settle(ready: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 5000
            while (!ready() && SystemClock.uptimeMillis() < until) SystemClock.sleep(30)
            assertTrue("viewport=$viewport main=$primary detail=$detail", ready())
            assertEquals("detail must move without a new composition", 1, starts.get())
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                settle { viewport.get() != null && viewport.get() == detail.get() && viewport.get() == primary.get() }
                val area = viewport.get()
                val x = area.center.x
                val y = area.center.y
                scenario.onActivity { folds = listOf(FoldBarrier(IntRect(x - 8, 0, x + 8, area.bottom), true)) }
                settle { primary.get() == area.copy(right = x - 8) && detail.get() == area.copy(left = x + 8) }
                scenario.onActivity { folds = listOf(FoldBarrier(IntRect(0, y, area.right, y), false)) }
                settle { primary.get() == area.copy(bottom = y) && detail.get() == area.copy(top = y) }
                scenario.onActivity { folds = emptyList() }
                settle { primary.get() == area && detail.get() == area }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
