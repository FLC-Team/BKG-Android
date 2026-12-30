package cn.flc.bk

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val SAMPLE_SIDE = 48

/** The same account may sign in again while an image is loading. Compare the session by identity. */
internal class CoverRequest(private val session: Any, private val song: Track) {
    fun current(owner: Any?, confirmed: Track?): Boolean = session === owner && song == confirmed
}

/** Reuse only the bounded thumbnail already prepared for the notification. Never retain
 * an original document, source URL or another playback service's artwork in the overlay.
 */
internal class NotificationArtwork(
    owner: Any, song: Track, revision: Int, private val thumbnail: ByteArray
) {
    private val request = CoverRequest(owner, song)
    private val localRevision = revision.takeIf { song.uri != null }

    fun current(session: Any?, track: Track?, revision: Int) =
        request.current(session, track) && (localRevision == null || localRevision == revision)

    suspend fun sample(context: Context) = context.sampleArtwork(thumbnail)
}

/** A missing cover should immediately revert to the user's shadow color. Sample only while
 * a reader is visible. A late decode cannot decorate a replacement track, local file or login.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun Context.notificationAccents(): Flow<Int?> =
    combine(Playback.notificationArtwork, Catalog.active, localCoverRevision) { cover, session, revision ->
        cover?.takeIf { session?.isCurrentSession() == true && it.current(session, Playback.state.value.current, revision) }
    }.distinctUntilChanged().transformLatest { cover ->
        emit(null)
        if (cover == null) return@transformLatest
        val color = try {
            cover.sample(this@notificationAccents)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("ThemeCover", "notification thumbnail unavailable: " + e.javaClass.simpleName)
            null
        }
        val active = Catalog.active.value
        if (color != null && Playback.notificationArtwork.value === cover && active?.isCurrentSession() == true &&
            cover.current(active, Playback.state.value.current, localCoverRevision.value)) emit(color)
    }

private fun Bitmap.sample(): Int? {
    if (width !in 1..64 || height !in 1..64) return null
    val pixels = IntArray(width * height)
    getPixels(pixels, 0, width, 0, 0, width, height)
    return coverAccent(pixels)
}

/** Decode a small owned bitmap. The visible player and the theme use the same authorized bytes. */
internal suspend fun Context.sampleArtwork(data: Any): Int? = withContext(Dispatchers.IO) {
    val thumb = (data as? ByteArray)?.decodeCover(SAMPLE_SIDE) ?: return@withContext null
    try { thumb.sample() } finally { thumb.recycle() }
}

/** Never subscribe to progress or pending tracks. Leaving cover mode disposes the entire sampling effect. */
@Composable
internal fun rememberCoverAccent(enabled: Boolean): Int? {
    if (!enabled) return null
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (!lifecycle.isAtLeast(Lifecycle.State.STARTED)) return null
    val context = LocalContext.current.applicationContext
    val active by Catalog.active.collectAsStateWithLifecycle()
    val session = active ?: return null
    val track by key(session) {
        remember { Playback.state.map { it.current }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = null)
    }
    val song = track ?: return null
    val request = remember(session, song) { CoverRequest(session, song) }
    fun valid() = request.current(Catalog.active.value, Playback.state.value.current)
    val data = key(request) { coverData(song) } ?: return null
    var accent by remember(request, data) { mutableStateOf<Int?>(null) }
    LaunchedEffect(request, data) {
        // Let the visible capsule populate the image cache, and skip transient selections.
        delay(220)
        if (!valid()) return@LaunchedEffect
        val sample = try {
            withTimeoutOrNull(4_000L) { context.sampleArtwork(data) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("ThemeCover", "thumbnail unavailable: " + e.javaClass.simpleName)
            null
        }
        if (valid()) accent = sample
    }
    return accent
}
