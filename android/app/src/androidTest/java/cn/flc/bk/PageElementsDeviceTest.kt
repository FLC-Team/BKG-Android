package cn.flc.bk

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color as Ink
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.CoverLyricsTransition
import cn.flc.bk.player.coverSquare
import cn.flc.bk.lyrics.lyricGlyphs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Sample a synthetic scene on the actual window compositor, including hardware layers. */
@RunWith(AndroidJUnit4::class)
class PageElementsDeviceTest {
    private class Scene {
        val bounds = Rect()
        var focused = false
        var next by mutableStateOf(false)
        var animated by mutableStateOf(true)
    }

    private fun exercise(
        content: @Composable Scene.() -> Unit,
        test: Scene.((String, (Bitmap) -> Boolean) -> Unit) -> Unit
    ) {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val scene = Scene()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val launch = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                scene.focused = LocalWindowInfo.current.isWindowFocused
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalWindowMotion provides scene.animated) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(200.dp).background(Ink.Black).onGloballyPositioned {
                            val rect = it.boundsInWindow()
                            scene.bounds.set(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
                        }) { scene.content() }
                    }
                }
            }
        }
        val samples = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        val handler = Handler(Looper.getMainLooper())
        monitor.addLifecycleCallback(launch)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var window: android.view.Window
                scenario.onActivity { window = it.window }
                scene.test { label, matches ->
                    val until = SystemClock.elapsedRealtime() + 5000
                    var found = false
                    do {
                        val latch = CountDownLatch(1)
                        var ok = false
                        handler.post {
                            if (scene.bounds.isEmpty || !scene.focused) latch.countDown()
                            else PixelCopy.request(window, Rect(scene.bounds), samples, { status ->
                                ok = status == PixelCopy.SUCCESS
                                latch.countDown()
                            }, handler)
                        }
                        assertTrue(latch.await(2, TimeUnit.SECONDS))
                        if (ok && matches(samples)) {
                            found = true
                            break
                        }
                        SystemClock.sleep(8)
                    } while (SystemClock.elapsedRealtime() < until)
                    assertTrue(label, found)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(launch)
            samples.recycle()
        }
    }

    @Test fun titleTravelsAcrossClippedListsInBothDirections() = exercise({
        PageElements(next, true, Modifier.fillMaxSize()) {
            key(next) {
                LazyColumn(Modifier.align(if (next) Alignment.BottomCenter else Alignment.TopCenter)
                    .size(24.dp).clipToBounds()) {
                    item {
                        Box(Modifier.size(24.dp).settingTitle(SettingsGroup.Lyrics).background(Ink.White))
                    }
                }
            }
        }
    }) { await ->
        fun moving(b: Bitmap) = (32..165).any { b.getPixel(100, it) == Color.WHITE } &&
            b.getPixel(100, 10) == Color.BLACK && b.getPixel(100, 190) == Color.BLACK
        await("First page") { it.getPixel(100, 10) == Color.WHITE }
        next = true
        await("Shared title above the clip") { moving(it) }
        await("Second page") { it.getPixel(100, 190) == Color.WHITE }
        next = false
        await("Return from visible position") { moving(it) }
        animated = false
        await("No residual overlay") { it.getPixel(100, 10) == Color.WHITE && !moving(it) }
    }

    @Test fun settingsRowKeepsItsSurfaceBehindTheDepartingTitle() = exercise({
        PageElements(if (next) 2 else 1, true, Modifier.fillMaxSize()) {
            if (next) Box(Modifier.align(Alignment.BottomCenter).size(24.dp)
                .settingTitle(SettingsGroup.Lyrics).background(Ink.White))
            else CompositionLocalProvider(LocalPageSurface provides Ink.Red) {
                Box(Modifier.fillMaxWidth().height(32.dp).background(Ink.Red), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(24.dp).settingTitle(SettingsGroup.Lyrics).background(Ink.White))
                }
            }
        }
    }) { await ->
        await("Title on colored row") { it.getPixel(100, 12) == Color.WHITE && it.getPixel(48, 12) == Color.RED }
        next = true
        await("No background cutout under the moving title") { b ->
            val row = b.getPixel(48, 12)
            Color.red(row) in 50..238 && b.getPixel(91, 12) == row &&
                (38..112).any { b.getPixel(100, it) == Color.WHITE }
        }
    }

    @Test fun favoritesEnterFromTheRightAsPreviousListLeavesToTheLeft() = exercise({
        val route = if (next) 2 else 3
        PageElements(pageOrder(route, rail = false), true, Modifier.fillMaxSize()) {
            key(next) {
                val favorite = next
                LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        Box(Modifier.padding(start = 86.dp, top = if (favorite) 132.dp else 12.dp)
                            .size(28.dp).background(if (favorite) Ink.Blue else Ink.Red))
                    }
                }
            }
        }
    }) { await ->
        fun bothMoving(b: Bitmap): Boolean {
            val red = Color.red(b.getPixel(83, 24))
            val blue = Color.blue(b.getPixel(117, 145))
            return red in 12..243 && blue in 12..243
        }
        await("Profile ready") { it.getPixel(96, 24) == Color.RED }
        next = true
        await("Old rows fade left while favorites enter from the right", ::bothMoving)
        await("Only favorites are left") { it.getPixel(96, 145) == Color.BLUE && it.getPixel(96, 24) == Color.BLACK }
        next = false
        await("Back reverses the transition", ::bothMoving)
        await("Profile restored") { it.getPixel(96, 24) == Color.RED && it.getPixel(96, 145) == Color.BLACK }
    }

    @Test fun dailySleeveMovesAndReturnsEvenWhenArtworkIsStillLoading() = exercise({
        MaterialTheme(colorScheme = lightColorScheme(surface = Ink.Red, primary = Ink.Red)) {
            PageElements(if (next) 1 else 0, true, Modifier.fillMaxSize()) {
                if (next) PrintedSleeve(Modifier.align(Alignment.BottomStart).size(48.dp), 48.dp,
                    null, daily = true, day = "today")
                else PrintedSleeve(Modifier.align(Alignment.TopEnd).size(68.dp), 68.dp,
                    null, daily = true, day = "today", interaction = rememberUpdatedState(0f))
            }
        }
    }) { await ->
        // The printed lettering crosses the centre. Check a patch of paper instead
        // of sampling an individual glyph whose rasterization depends on the font.
        fun paper(b: Bitmap, left: Int, top: Int) = (left until left + 22).sumOf { x ->
            (top until top + 15).count { y -> Color.red(b.getPixel(x, y)) > 210 }
        } > 180
        fun inFlight(b: Bitmap) = paper(b, 89, 90)
        await("Daily card") { paper(it, 154, 5) && !inFlight(it) }
        next = true
        await("Sleeve moves into today's detail", ::inFlight)
        await("Daily detail") { paper(it, 12, 154) && !inFlight(it) }
        next = false
        await("Sleeve returns to the tilted card", ::inFlight)
        await("Daily card restored") {
            paper(it, 154, 5) && !inFlight(it) && !paper(it, 12, 154)
        }
    }

    @Test fun neighbouringLyricKeepsItsColourAndReturnsToSharpText() = exercise({
        val layout = remember { mutableStateOf<TextLayoutResult?>(null) }
        val radius = rememberUpdatedState(if (next) 4f else 0f)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("III", Modifier.lyricGlyphs(radius, layout, Ink.Green),
                color = Ink.Green, fontSize = 42.sp, onTextLayout = { layout.value = it })
        }
    }) { await ->
        fun peak(b: Bitmap): Int {
            var high = 0
            for (y in 64..136) for (x in 44..156) {
                val pixel = b.getPixel(x, y)
                high = maxOf(high, Color.green(pixel) - Color.red(pixel))
            }
            return high
        }
        await("Sharp lyric") { peak(it) > 235 }
        next = true
        await("Soft, still visible glyphs") { peak(it) in 24..227 }
        next = false
        await("Lyric regained focus") { peak(it) > 235 }
    }

    @Test fun coverInkAndLyricsOverlapAndCanReverseWithoutLeavingTwoPages() = exercise({
        CoverLyricsTransition(next, animated, Modifier.fillMaxSize(), { panel, wash ->
            BoxWithConstraints(panel, contentAlignment = Alignment.Center) {
                Box(wash.coverSquare(160.dp, constraints).background(Ink.Red))
            }
        }) { panel ->
            Box(panel, contentAlignment = Alignment.Center) {
                Box(Modifier.size(120.dp, 20.dp).background(Ink.Green))
            }
        }
    }) { await ->
        // Sample above and below the rising text. A uniform fade cannot produce
        // unmodified, feathered and erased parts of the same cover in one frame.
        fun dissolving(b: Bitmap): Boolean {
            if (b.getPixel(12, 80) != Color.BLACK || Color.green(b.getPixel(100, 100)) !in 1..254) return false
            var dry = 0
            var edge = 0
            var clear = 0
            for (y in 24..176 step 4) if (y !in 88..120) {
                for (x in 24..176 step 4) when (Color.red(b.getPixel(x, y))) {
                    0 -> clear++
                    255 -> dry++
                    else -> edge++
                }
            }
            return dry > 25 && edge > 25 && clear > 25
        }
        await("Cover") { it.getPixel(100, 100) == Color.RED && it.getPixel(12, 80) == Color.BLACK }
        next = true
        await("Stationary cover dissolves into the lyrics", ::dissolving)
        next = false
        await("Reversed") { it.getPixel(100, 100) == Color.RED }
        next = true
        await("Only lyrics remain") { it.getPixel(100, 100) == Color.GREEN && it.getPixel(100, 80) == Color.BLACK }
        next = false
        await("Ink restores the cover", ::dissolving)
        animated = false
        await("Static replacement") { it.getPixel(100, 100) == Color.RED }
    }
}
