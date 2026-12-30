package cn.flc.bk.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.ActiveScope
import cn.flc.bk.Catalog
import cn.flc.bk.CoverSurface
import cn.flc.bk.PlayerCoverData
import cn.flc.bk.localCoverRevision
import cn.flc.bk.motionDuration
import cn.flc.bk.recordingId
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.size.Scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Smooth value noise. Keep the grain fixed to the paper as the edge advances. */
private fun grain(x: Float, y: Float): Float {
    fun sample(i: Int, j: Int): Float {
        val seed = (i * 1836311903) xor (j * 297121507) xor 92821
        val n = (seed xor (seed ushr 16)) * 0x45d9f3b
        return ((n xor (n ushr 16)) and 65535) / 32768f - 1f
    }
    fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t * t * (3f - 2f * t)
    val i = x.toInt()
    val j = y.toInt()
    return mix(mix(sample(i, j), sample(i + 1, j), x - i),
        mix(sample(i, j + 1), sample(i + 1, j + 1), x - i), y - j)
}

/** Each pixel stores how early the ink reaches it. Smaller pools join the main bloom.
 * Five scales of grain break up both the silhouette and the tiny capillary edges.
 */
internal fun inkField(side: Int): IntArray {
    val arrival = FloatArray(side * side) { index ->
        val x = (index % side + .5f) / side
        val y = (index / side + .5f) / side
        fun distance(dx: Float, dy: Float) = sqrt(dx * dx + dy * dy)
        val front = minOf(distance(x - .43f, y - .47f),
            .19f + 1.35f * distance(x - .7f, y - .28f),
            .26f + 1.4f * distance(x - .29f, y - .78f))
        front + .125f * grain(x * 4, y * 4) + .074f * grain(x * 9, y * 9) +
            .043f * grain(x * 21, y * 21) + .026f * grain(x * 47, y * 47) + .016f * grain(x * 103, y * 103)
    }
    val end = arrival.max()
    val scale = 253f / (end - arrival.min())
    return IntArray(arrival.size) { (1 + ((end - arrival[it]) * scale).roundToInt()) shl 24 }
}

// One shared texture, computed off the main thread. No photograph or account data in the mask.
private val inkTexture by lazy {
    val side = 256
    Bitmap.createBitmap(inkField(side), side, side, Bitmap.Config.ARGB_8888).asImageBitmap()
}

internal suspend fun loadInkTexture(): ImageBitmap = withContext(Dispatchers.Default) { inkTexture }

private class Frame(val recording: String, val image: ImageBitmap?)
private class Wash(val target: Frame, val paper: ImageBitmap) {
    val progress = Animatable(0f)
}

/** A drag may hide the capsule before the large decode is ready. Only this window's
 * mounted capsule can lend its currently authorized thumbnail to the expanding cover.
 */
internal class CapsuleArtwork {
    class Thumbnail(val session: ActiveScope, val revision: Int, val track: Track, val image: ImageBitmap)
    var current by mutableStateOf<Thumbnail?>(null)
}

internal val LocalCapsuleArtwork = staticCompositionLocalOf<CapsuleArtwork?> { null }

/** Isolate the affected layer. Keep the spreading ink when painting a new cover,
 * or remove it from the outgoing cover to reveal the scene behind the lyrics.
 */
internal fun Modifier.inkMask(
    paper: ImageBitmap, progress: State<Float>, seed: Int = 0, erase: Boolean = false
) = graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}.drawWithCache {
    val width = if (seed and 1 == 0) 1f else -1f
    val height = if (seed and 2 == 0) 1f else -1f
    val bounds = IntSize(size.width.roundToInt(), size.height.roundToInt())
    val blend = if (erase) BlendMode.DstOut else BlendMode.DstIn
    val gain = 5f
    val filter = ColorMatrix().apply { this[3, 3] = gain }
    onDrawWithContent {
        drawContent()
        filter[3, 4] = 255f * ((gain + 1f) * progress.value - gain)
        scale(width, height) {
            drawImage(paper, dstSize = bounds, colorFilter = ColorFilter.colorMatrix(filter), blendMode = blend)
        }
    }
}

/** Use the same orientation-aware decoder as list covers. Only authorized bytes enter
 * this request, and only the visible surfaces own the result.
 */
private suspend fun Context.decodePlayerCover(bytes: ByteArray, side: Int): ImageBitmap? {
    val result = imageLoader.execute(ImageRequest.Builder(this).data(bytes).size(side).scale(Scale.FIT)
        .allowHardware(false).memoryCachePolicy(CachePolicy.DISABLED)
        .diskCachePolicy(CachePolicy.DISABLED).networkCachePolicy(CachePolicy.DISABLED).build())
    if (result is ErrorResult) Log.w("InkCover", "Decode failed: " + result.throwable.javaClass.simpleName)
    return (result.drawable as? BitmapDrawable)?.bitmap?.asImageBitmap()
}

@Composable
private fun CoverFrame(image: ImageBitmap?, modifier: Modifier = Modifier) {
    CoverSurface(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        if (image != null) Image(image, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
    }
}

/** A replacement cancels the previous decode. Do not commit a placeholder during a
 * load: the prior cover can finish its ongoing wash while its successor is prepared.
 */
@Composable
private fun rememberDecodedCover(recording: String, picture: PlayerCoverData, side: Int): Frame? {
    val context = LocalContext.current
    var ready by remember { mutableStateOf<Frame?>(null) }
    LaunchedEffect(recording, picture, side) {
        if (picture.loading || side <= 0) return@LaunchedEffect
        ready = Frame(recording, picture.bytes?.let { context.decodePlayerCover(it, side) })
    }
    return ready
}

/** The player and capsule share a read with their own palette/anchor. Keep the last
 * rendered pixels while loading, never an old request, click target or playback state.
 */
@Composable
internal fun InkCover(
    song: Track, picture: PlayerCoverData, animated: Boolean, modifier: Modifier, capsule: Boolean = false
) {
    val session = Catalog.active.collectAsState().value
    val revision by localCoverRevision.collectAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val lowMemory = lowMemoryPlayer()
    // An outgoing cover loses input before its visual transition finishes.
    // Keep the same base and wash until it leaves composition.
    val duration = if (animated && !lowMemory) motionDuration(600) else 0
    val slot = LocalCapsuleArtwork.current
    var side by remember { mutableIntStateOf(0) }
    var lifetime by remember { mutableIntStateOf(0) }
    LifecycleStartEffect(slot, capsule) {
        // A stopped window can skip recomposition until it resumes. Start from empty
        // layers even if STARTED -> STOPPED -> STARTED was coalesced into one frame.
        onStopOrDispose {
            lifetime++
            if (capsule) slot?.current = null
        }
    }
    Box(modifier.onSizeChanged { side = minOf(it.width, it.height, if (lowMemory) 512 else 1024) }) {
        if (lifecycle.isAtLeast(Lifecycle.State.STARTED) && session?.isCurrentSession() == true) {
            key(session, revision, lifetime) {
                val ready = if (picture.loading && duration == 0) null
                    else rememberDecodedCover(song.recordingId, picture, side)
                val current = ready?.takeIf { picture.bytes != null && it.recording == song.recordingId }?.image
                val thumbnail = if (capsule || slot == null || ready != null) null else slot.current?.takeIf {
                    it.session === session && it.revision == revision && it.track == song
                }?.image
                if (duration > 0) CoverLayers(ready, duration, thumbnail)
                else CoverFrame(current ?: thumbnail)
                if (capsule && slot != null) DisposableEffect(slot, song, current) {
                    val preview = current?.let { CapsuleArtwork.Thumbnail(session, revision, song, it) }
                    slot.current = preview
                    onDispose { if (slot.current === preview) slot.current = null }
                }
            }
        } else CoverFrame(null)
    }
}

@Composable
private fun CoverLayers(ready: Frame?, duration: Int, thumbnail: ImageBitmap?) {
    var base by remember { mutableStateOf(ready) }
    var wash by remember { mutableStateOf<Wash?>(null) }
    LaunchedEffect(ready, duration) {
        val next = ready ?: return@LaunchedEffect
        if (next.image != null) {
            // Retarget a rapid skip from the current mask position without a flash.
            wash?.let { prior ->
                val reverse = next.recording == base?.recording
                prior.progress.animateTo(if (reverse) 0f else 1f, tween(minOf(90, duration)))
                if (!reverse) base = prior.target
                wash = null
            }
            if (base != null && base?.recording != next.recording) {
                val layer = Wash(next, loadInkTexture())
                wash = layer
                layer.progress.animateTo(1f, tween(duration, easing = LinearEasing))
            }
        }
        base = next
        wash = null
    }
    CoverFrame((base ?: ready)?.image ?: thumbnail)
    wash?.let {
        CoverFrame(it.target.image, Modifier.inkMask(it.paper, it.progress.asState(), it.target.recording.hashCode()))
    }
}
