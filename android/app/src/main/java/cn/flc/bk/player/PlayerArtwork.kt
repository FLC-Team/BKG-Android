package cn.flc.bk.player

import android.app.ActivityManager
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.coverAccent
import cn.flc.bk.decodeCover
import cn.flc.bk.mixRgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** The player and its preview share one immutable set of bounded textures for the current authorized bytes. */
@Immutable
internal class PlayerArtwork(
    val detail: ArtworkDetail = ArtworkDetail.Accent,
    val accent: Int? = null,
    val cover: ImageBitmap? = null,
    val frost: ImageBitmap? = null,
    val acrylic: ImageBitmap? = null,
    val stream: ImageBitmap? = null
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private val textures = Dispatchers.Default.limitedParallelism(1)

@Composable
internal fun lowMemoryPlayer(): Boolean {
    val context = LocalContext.current.applicationContext
    return remember(context) {
        context.getSystemService(ActivityManager::class.java)?.let { it.isLowRamDevice || it.memoryClass <= 128 } == true
    }
}

/** Never recycle a bitmap published to Compose. Temporary samples are owned and released on the worker. */
private inline fun <T> Bitmap.sample(side: Int, read: (IntArray, Int, Int) -> T): T {
    val scale = minOf(1f, side.toFloat() / maxOf(width, height))
    val w = (width * scale).roundToInt().coerceAtLeast(1)
    val h = (height * scale).roundToInt().coerceAtLeast(1)
    val bitmap = Bitmap.createScaledBitmap(this, w, h, true)
    return try {
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        read(pixels, w, h)
    } finally {
        if (bitmap !== this) bitmap.recycle()
    }
}

private fun Bitmap.prepareArtwork(detail: ArtworkDetail, lowMemory: Boolean): PlayerArtwork {
    val accent = sample(48) { pixels, _, _ -> coverAccent(pixels) }
    if (detail == ArtworkDetail.Accent) return PlayerArtwork(detail, accent)
    return sample(if (lowMemory) 64 else 96) { pixels, w, h ->
        fun image(values: IntArray) = Bitmap.createBitmap(values, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
        val frost = softenPixels(pixels, w, h, if (lowMemory) 5 else 8)
        val glass = softenPixels(pixels, w, h, if (lowMemory) 2 else 3)
        PlayerArtwork(detail, accent, asImageBitmap(), image(frost), image(glass), image(featherPixels(glass, w, h)))
    }
}

/** A clearly identified, generated landscape for previewing cover effects before a real album image is available. */
@Composable
internal fun rememberSampleCover(needed: Boolean): PlayerArtwork? {
    var sample by remember { mutableStateOf<PlayerArtwork?>(null) }
    LaunchedEffect(needed) {
        if (!needed || sample != null) return@LaunchedEffect
        sample = withContext(textures) {
            val pixels = IntArray(96 * 96) { i ->
                val x = i % 96
                val y = i / 96
                val color = when {
                    y > 77 - x / 3 -> 0x12456b
                    y > 46 + x / 3 -> 0x138c98
                    (x - 65) * (x - 65) + (y - 36) * (y - 36) < 270 -> 0xffe79c
                    else -> mixRgb(0x442865, 0xff7451, (y / 58f).coerceAtMost(1f))
                }
                color or 0xff000000.toInt()
            }
            Bitmap.createBitmap(pixels, 96, 96, Bitmap.Config.ARGB_8888)
                .prepareArtwork(ArtworkDetail.Cover, lowMemory = false)
        }
    }
    return sample
}

/** Default glow needs only the existing small sample. Slider changes, time ticks and mode switches do not decode. */
@Composable
internal fun rememberPlayerArtwork(
    bytes: ByteArray?, ready: Boolean, detail: ArtworkDetail, lowMemory: Boolean
): PlayerArtwork {
    var artwork by remember(bytes) { mutableStateOf<PlayerArtwork?>(null) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible = lifecycle.isAtLeast(Lifecycle.State.STARTED)
    LaunchedEffect(bytes, visible, ready, detail, lowMemory) {
        if (bytes == null || !visible || !ready || artwork?.let { it.detail >= detail } == true) return@LaunchedEffect
        artwork = try {
            withContext(textures) {
                val bitmap = bytes.decodeCover(if (lowMemory) detail.smallSide else detail.side)
                    ?: return@withContext PlayerArtwork(detail)
                try {
                    bitmap.prepareArtwork(detail, lowMemory)
                } finally {
                    if (detail == ArtworkDetail.Accent) bitmap.recycle()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Player", "Background cover unavailable: ${e.javaClass.simpleName}")
            PlayerArtwork(detail)
        }
    }
    return artwork ?: remember { PlayerArtwork() }
}
