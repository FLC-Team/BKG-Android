package cn.flc.bk.player

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.BackgroundState
import cn.flc.bk.LocalAppBackground
import cn.flc.bk.LocalPalette
import cn.flc.bk.MainActivity
import cn.flc.bk.palette
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerBackgroundDeviceTest {
    /** An asymmetric hard edge makes the two blur radii distinguishable without matching device colors. */
    private fun syntheticPng(): ByteArray {
        val pixels = IntArray(960 * 480) { index ->
            val x = index % 960
            val y = index / 960
            when {
                x < 320 + y / 2 -> 0xff254ec2.toInt()
                y < 160 -> 0xffffa237.toInt()
                else -> 0xff0a976e.toInt()
            }
        }
        val source = Bitmap.createBitmap(pixels, 960, 480, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use {
                assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            source.recycle()
        }
    }

    private class Frame(
        val full: PlayerArtwork,
        val low: PlayerArtwork,
        val texture: PlayerArtwork,
        val accent: PlayerArtwork,
        val scenes: Map<String, PlayerScene>
    )

    /** Separate composition slots exercise each decode budget, even though all use the same bytes. */
    @Composable
    private fun Gallery(png: ByteArray, hasCover: Boolean, drawn: (Frame) -> Unit) {
        val full = rememberPlayerArtwork(if (hasCover) png else null, true, ArtworkDetail.Cover, false)
        val low = rememberPlayerArtwork(png, true, ArtworkDetail.Cover, true)
        val texture = rememberPlayerArtwork(png, true, ArtworkDetail.Texture, false)
        val accent = rememberPlayerArtwork(png, true, ArtworkDetail.Accent, true)
        if ((hasCover && full.detail != ArtworkDetail.Cover) || low.detail != ArtworkDetail.Cover ||
            texture.detail != ArtworkDetail.Texture || accent.accent == null) return

        val scenes = playerBackgroundNames.keys.associateWith { mode ->
            // Exercise missing custom artwork without looking up any real document.
            rememberPlayerScene(PlayerBackground(mode), full, custom = null)
        } + ("mainFlow" to rememberPlayerScene(PlayerBackground("main", flow = true), full, custom = null))
        val frame = Frame(full, low, texture, accent, scenes)
        Column(Modifier.drawWithContent {
            drawContent()
            drawn(frame)
        }) {
            for (row in scenes.values.chunked(3)) {
                Row {
                    for (scene in row) {
                        Box(Modifier.size(64.dp, 48.dp)) {
                            PlayerBackdrop(scene, Color.Blue, playing = false, reduced = true)
                        }
                    }
                }
            }
        }
    }

    private fun checkSize(image: ImageBitmap?, width: Int) {
        val bitmap = checkNotNull(image)
        assertEquals(width, bitmap.width)
        assertEquals(width / 2, bitmap.height)
    }

    private fun checkTextures(art: PlayerArtwork, coverSide: Int, blurSide: Int) {
        assertNotNull(art.accent)
        checkSize(art.cover, coverSide)
        checkSize(art.frost, blurSide)
        checkSize(art.acrylic, blurSide)
        checkSize(art.stream, blurSide)
        val glass = checkNotNull(art.acrylic).asAndroidBitmap()
        assertFalse(glass.sameAs(checkNotNull(art.frost).asAndroidBitmap()))
        assertFalse(glass.sameAs(checkNotNull(art.stream).asAndroidBitmap()))
    }

    @Test fun syntheticCoverDrawsAllModesAndClearingItDropsEveryOldTexture() {
        val png = syntheticPng()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val rendered = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        var hasCover by mutableStateOf(true)
        var first: Frame? = null
        var last: Frame? = null
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    val present = hasCover
                    CompositionLocalProvider(LocalPalette provides palette(false),
                        LocalAppBackground provides remember { BackgroundState(null) }) {
                        MaterialTheme {
                            Gallery(png, present) { frame ->
                                if (present && first == null) {
                                    first = frame
                                    rendered.countDown()
                                } else if (!present && last == null) {
                                    last = frame
                                    cleared.countDown()
                                }
                            }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("Decoded gallery never drew", rendered.await(10, TimeUnit.SECONDS))
                val frame = checkNotNull(first)
                checkTextures(frame.full, 720, 96)
                checkTextures(frame.low, 384, 64)
                checkTextures(frame.texture, 96, 96)
                assertNotNull(frame.accent.accent)
                assertNull(frame.accent.cover)
                assertNull(frame.accent.frost)
                assertNull(frame.accent.acrylic)
                assertNull(frame.accent.stream)
                val layers = frame.scenes.mapValues { it.value.layer }
                assertEquals(BackgroundLayer("glow", null), layers["glow"])
                assertEquals(BackgroundLayer("cover", frame.full.cover), layers["cover"])
                assertEquals(BackgroundLayer("frosted", frame.full.frost), layers["frosted"])
                assertEquals(BackgroundLayer("acrylic", frame.full.acrylic), layers["acrylic"])
                assertEquals(BackgroundLayer("quicksand", frame.full.frost, frame.full.stream), layers["quicksand"])
                assertEquals(BackgroundLayer("glow", null), layers["custom"])
                assertEquals(BackgroundLayer("main", null, frame.full.stream, frame.full.frost), layers["mainFlow"])

                scenario.onActivity { hasCover = false }
                assertTrue("Gallery never redrew after cover removal", cleared.await(10, TimeUnit.SECONDS))
                val empty = checkNotNull(last)
                assertNull(empty.full.accent)
                assertNull(empty.full.cover)
                assertEquals(layers.keys, empty.scenes.keys)
                for ((mode, scene) in empty.scenes) {
                    val fallback = if (mode == "main" || mode == "mainFlow") "main" else "glow"
                    assertEquals(mode, BackgroundLayer(fallback, null), scene.layer)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
