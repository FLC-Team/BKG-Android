package cn.flc.bk

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.QueueLibraryAction
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

internal class FavoriteResult(
    val song: Track, val removed: Boolean, val cloud: AccountMusic? = null,
    val local: LibraryRead<List<Track>>? = null, private val at: Long = android.os.SystemClock.elapsedRealtime()
) {
    fun valid(now: Long) = now - at in 0L until 5000L
}

/** One operation per recording in this browser. The write can finish before Room publishes
 * the new membership. Keep duplicate rows locked through that gap, including rapid taps.
 */
internal class LocalFavoriteWrites {
    private val writing = mutableStateMapOf<String, Unit>()
    fun pending(id: String) = id in writing

    suspend fun run(
        id: String, liked: Boolean, reads: StateFlow<LibraryRead<List<Track>>>, save: suspend () -> Unit
    ) {
        if (writing.put(id, Unit) != null) return
        try {
            save()
            // A second window may already have reversed the change before invalidation.
            // Do not wait indefinitely for a state that may have been coalesced away.
            withTimeoutOrNull(5_000L) {
                reads.first { !it.available || it.value.orEmpty().any { song -> song.recordingId == id } != liked }
            }
        } finally {
            writing.remove(id)
        }
    }
}

/** The local-favorites shelf always manages its own records. Signing in must never
 * turn an unavailable account action into an implicit change to local favorites.
 */
internal class SongFavorites(
    private val collection: QueueCollection,
    private val signedIn: Boolean,
    private val writing: LocalFavoriteWrites,
    private val accepts: (Track) -> Boolean,
    private val send: (Track, QueueLibraryAction) -> Unit
) {
    data class Heart(val checked: Boolean, val action: QueueLibraryAction?, val notice: String? = null,
                     val updating: Boolean = false)

    // Removal targets every matching file in the account's favorites. A number from
    // the displayed album or another playlist cannot stand in for a missing file ID.
    private val unnumbered by lazy(LazyThreadSafetyMode.NONE) {
        collection.account?.hearts.orEmpty().asSequence()
            .filterNot { safeId(it.fileId) }.mapNotNull { it.libraryHash }.toSet()
    }

    fun heart(song: Track, localShelf: Boolean): Heart {
        if (song.unavailable || song.recordingId.isBlank() || !accepts(song)) return Heart(false, null)
        val row = collection.membership(song)
        if (!signedIn || localShelf || song.uri != null || song.isCloud) {
            if (writing.pending(song.recordingId)) return Heart(row.local == true, null, "本机喜欢更新中", updating = true)
            return when (row.local) {
                true -> Heart(true, QueueLibraryAction.UnlikeLocal)
                false -> Heart(false, QueueLibraryAction.LikeLocal)
                null -> Heart(false, null)
            }
        }
        val account = collection.account
        if (safeId(row.favoriteId.orEmpty())) {
            if (row.cloud == true && song.libraryHash !in unnumbered) {
                return Heart(true, QueueLibraryAction.UnlikeCloud)
            }
            if (row.cloud == false && song.title.isNotBlank() && song.title.length <= 1000) {
                return Heart(false, QueueLibraryAction.LikeCloud)
            }
        }
        val checked = account?.contains(song) == true
        val notice = when {
            account?.pending != null -> "云端收藏待核对"
            account?.busy == true -> "云端收藏更新中"
            checked -> "已喜欢，云端收藏只读"
            else -> null
        }
        // Every cloud write has a pending receipt until reconciliation. Only an idle,
        // unresolved receipt invalidates the previously confirmed membership.
        return Heart(checked, null, notice, updating = account?.busy == true)
    }

    fun submit(song: Track, localShelf: Boolean, shown: Heart) {
        val action = shown.action ?: return
        if (heart(song, localShelf) == shown) send(song, action)
    }
}

/** Use the same membership and write recheck as the queue menu. A captured control
 * cannot change accounts, follow a new binding or outlive a replaced Room result.
 */
@Composable
internal fun rememberSongFavorites(model: BrowseModel): SongFavorites {
    val likes by model.likes.collectAsStateWithLifecycle()
    val account = model.accountMusic
    val offline = model.disconnected
    return remember(model, likes, account, offline) {
        val shown = QueueCollection(likes, account, offline)
        SongFavorites(shown, model.signedIn, model.localFavoriteWrites, model::canEditQueue) { song, action ->
            // A lifecycle restart can re-emit an equal immutable list with a new identity.
            // The model still checks the exact login and the live membership before writing.
            if (shown.likes == model.likes.value && account == model.accountMusic && offline == model.disconnected) {
                model.fromQueue(shown, song, action)
            }
        }
    }
}

/** A stable 48 dp column prevents title and duration jumps when a write starts or ends.
 * Non-interactive slots consume stray taps instead of forwarding them to row playback.
 */
@Composable
internal fun SongFavorite(
    song: Track, favorites: SongFavorites, localShelf: Boolean, visible: () -> Boolean
) {
    val heart by remember(song, favorites, localShelf) { derivedStateOf { favorites.heart(song, localShelf) } }
    val colors = MaterialTheme.colorScheme
    val glyph = if (heart.checked) Icons.Default.Favorite else Icons.Default.FavoriteBorder
    val action = heart.action
    val ink = Modifier.favoriteInk(song, localShelf, heart)
    if (action != null) {
        key(song, favorites, action) {
            val scope = rememberCoroutineScope()
            IconToggleButton(heart.checked, {
                if (scope.isActive && visible()) favorites.submit(song, localShelf, heart)
            }, Modifier.size(48.dp)) {
                PageIcon(glyph, "${action.label}，${song.title}", ink,
                    tint = if (heart.checked) colors.primary else colors.onSurfaceVariant)
            }
        }
    } else {
        Box(Modifier.size(48.dp).clearAndSetSemantics {
            heart.notice?.let { contentDescription = "${it}，${song.title}" }
        }.clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
            if (heart.notice != null) PageIcon(glyph, null, tint = colors.onSurface.copy(alpha = .38f))
        }
    }
}
