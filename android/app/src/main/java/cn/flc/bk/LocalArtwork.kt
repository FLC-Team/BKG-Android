package cn.flc.bk

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val MAX_SOURCE_BYTES = 12 * 1024 * 1024
private const val MAX_COVER_SIDE = 1024
private val albumArt = Regex("""content://media/[A-Za-z0-9_-]+/audio/albumart/[1-9][0-9]*""")
internal val localCoverRevision = MutableStateFlow(0)

private val compressedCovers by lazy {
    object : LruCache<String, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = key.length * 2 + value.size + 128
    }
}

// Keep concurrent decoder allocations bounded, and share a single extraction for simultaneous views.
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private val decoder = Dispatchers.IO.limitedParallelism(2)
private val locks = Array(16) { Mutex() }

internal fun refreshLocalArtwork() {
    localCoverRevision.update { it + 1 }
    compressedCovers.evictAll()
}

/** An album is not an audio file. Two tracks on the same album may embed different pictures. */
internal fun Track.coverKey(): String? = uri ?: artwork.takeIf { it.isNotBlank() } ?: catalogueRequest()?.id

internal data class CoverSize(val sample: Int, val width: Int, val height: Int)

/** Read bounds first. Subsample while decoding, then shrink without upscaling or changing aspect ratio. */
internal fun coverSize(width: Int, height: Int, limit: Int): CoverSize {
    checkImageBounds(width, height)
    require(limit in 1..MAX_COVER_SIDE)
    val side = maxOf(width, height)
    var sample = 1
    while (side / (sample * 2) >= limit) sample *= 2
    val scale = minOf(1.0, limit.toDouble() / side)
    return CoverSize(sample, (width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
}

internal fun ByteArray.decodeCover(limit: Int): Bitmap? {
    if (size !in 1..MAX_SOURCE_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(this, 0, size, bounds)
    val plan = coverSize(bounds.outWidth, bounds.outHeight, limit)
    val options = BitmapFactory.Options().apply { inSampleSize = plan.sample }
    val decoded = BitmapFactory.decodeByteArray(this, 0, size, options) ?: return null
    if (decoded.width == plan.width && decoded.height == plan.height) return decoded
    return Bitmap.createScaledBitmap(decoded, plan.width, plan.height, true).also {
        if (it !== decoded) decoded.recycle()
    }
}

/** Always re-encode notification pixels, stripping EXIF, source URIs and original container metadata. */
internal fun Bitmap.jpeg(maxBytes: Int): ByteArray? {
    val output = ByteArrayOutputStream()
    for (quality in intArrayOf(88, 70, 50)) {
        output.reset()
        if (compress(Bitmap.CompressFormat.JPEG, quality, output) && output.size() in 1..maxBytes) {
            return output.toByteArray()
        }
    }
    return null
}

internal fun ByteArray.normalizeCover(): ByteArray? {
    if (size !in 1..MAX_SOURCE_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(this, 0, size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    if (maxOf(bounds.outWidth, bounds.outHeight) <= MAX_COVER_SIDE && size <= 512 * 1024) return this
    val picture = decodeCover(MAX_COVER_SIDE) ?: return null
    return try { picture.jpeg(512 * 1024) } finally { picture.recycle() }
}

private fun Context.extractCover(uri: Uri, artwork: String): ByteArray? {
    try {
        val reader = MediaMetadataRetriever()
        val picture = try {
            reader.setDataSource(this, uri)
            reader.embeddedPicture
        } finally {
            reader.release()
        }
        picture?.normalizeCover()?.let { return it }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        if (e is SecurityException) return null
        Log.w("Cover", "embedded picture: " + e.javaClass.simpleName)
    }
    if (!albumArt.matches(artwork)) return null
    return try {
        contentResolver.openInputStream(Uri.parse(artwork))?.use {
            it.readImageBytes(MAX_SOURCE_BYTES).normalizeCover()
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        // Most albums without artwork have a valid-looking MediaStore ID but no readable picture.
        if (e !is java.io.FileNotFoundException) Log.w("Cover", "album: " + e.javaClass.simpleName)
        null
    }
}

private suspend fun Context.localPicture(song: Track): ByteArray? = withContext(decoder) {
    val raw = song.uri ?: return@withContext null
    val uri = Uri.parse(raw)
    if (uri.scheme != "content" || uri.authority.isNullOrBlank()) return@withContext null
    val revision = localCoverRevision.value
    val key = "$revision:$raw"
    locks[raw.hashCode() and 15].withLock {
        ensureActive()
        // A cached result must not bypass a revoked permission, even before the next scan.
        if (!canReadArtwork(uri)) {
            compressedCovers.remove(key)
            return@withLock null
        }
        val bytes = compressedCovers.get(key) ?: run {
            val result = extractCover(uri, song.artwork) ?: byteArrayOf()
            ensureActive()
            if (revision == localCoverRevision.value) compressedCovers.put(key, result)
            result
        }
        bytes.takeIf { it.isNotEmpty() }
    }
}

private fun Context.canReadArtwork(uri: Uri): Boolean = try {
    (uri.authority == MediaStore.AUTHORITY && checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED) ||
        checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
        PackageManager.PERMISSION_GRANTED
} catch (e: SecurityException) {
    false
}

/** A pending read can still replace the previous cover. A completed miss must retire it. */
internal class PlayerCoverData(val bytes: ByteArray? = null, val loading: Boolean = false)
private val pendingCover = PlayerCoverData(loading = true)
private val missingCover = PlayerCoverData()

@Composable
fun coverData(song: Track): ByteArray? = playerCoverData(song).bytes

/** Only new readers wait. Rows crossed in a fling are typically disposed within the
 * grace period. A scrollbar jump can replace the entire viewport without a fling.
 */
internal suspend fun awaitCoverStart(scrolling: Boolean, seeking: () -> Boolean) {
    if (scrolling) delay(160)
    if (seeking()) snapshotFlow(seeking).first { !it }
}

/** Local sources stay in memory. Remote sources are held only while this surface is visible.
 * Leaving the foreground also drops a local result until its permission has been checked again.
 */
@Composable
internal fun playerCoverData(song: Track): PlayerCoverData {
    if (song.uri == null && song.artwork.isBlank() && !song.canOpenCatalogue()) return missingCover
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val session = remember(song.id, song.artwork) { Catalog.active.value } ?: return missingCover
    val gestures = LocalSongGestures.current
    val list = LocalCoverList.current ?: gestures?.position
    val revision = if (song.uri == null) 0 else localCoverRevision.collectAsState().value
    var picture by remember(session, song.id, song.uri, song.artwork, revision) { mutableStateOf(pendingCover) }
    LaunchedEffect(lifecycle, session, song.id, song.uri, song.artwork, revision) {
        // Sample inside the effect. Scroll changes must never restart an existing cover lease.
        awaitCoverStart(list?.isScrollInProgress == true) { gestures?.seeking == true }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                if (song.uri != null) {
                    val data = context.localPicture(song)
                    if (session.isCurrentSession()) picture = PlayerCoverData(data)
                    awaitCancellation()
                } else {
                    // Only a missing result can reach the next event. A visible success holds
                    // its lease until disposal and never downloads again on a connectivity change.
                    session.imageRequests.collect {
                        ArtworkCache.display(context, session, song, background = false) { bytes ->
                            withContext(Dispatchers.Main.immediate) {
                                if (session.isCurrentSession()) picture = PlayerCoverData(bytes)
                            }
                            awaitCancellation()
                        }
                        // A successful display holds its lease above until cancellation.
                        picture = missingCover
                    }
                }
            } finally {
                picture = pendingCover
            }
        }
    }
    return if (session.isCurrentSession()) picture else missingCover
}

private suspend fun Context.surfacePicture(track: Track): ByteArray? {
    if (track.uri != null) return localPicture(track)
    val session = Catalog.active.value ?: return null
    if (Playback.state.value.current != track) return null
    var result: ByteArray? = null
    ArtworkCache.display(applicationContext, session, track, background = true) { result = it }
    return result.takeIf { session.isCurrentSession() && Playback.state.value.current == track }
}

internal suspend fun widgetCover(context: Context, track: Track): Bitmap? =
    withContext(decoder) { context.surfacePicture(track)?.decodeCover(160) }

internal fun ByteArray.notificationPicture(): ByteArray? {
    val thumbnail = decodeCover(320) ?: return null
    return try { thumbnail.jpeg(112 * 1024) } finally { thumbnail.recycle() }
}

/** Metadata is optional. A bad picture must not change playback success or failure. */
internal suspend fun notificationCover(context: Context, track: Track): ByteArray? = withContext(decoder) {
    try {
        context.surfacePicture(track)?.notificationPicture()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w("Cover", "notification: " + e.javaClass.simpleName)
        null
    }
}
