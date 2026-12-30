package cn.flc.bk

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// Ownership of a newly acquired grant and the corresponding Room transaction move together.
internal val audioLinkWrites = Mutex()

internal fun Context.audioGrants() = contentResolver.persistedUriPermissions
    .filter { it.isReadPermission }.mapTo(mutableSetOf()) { it.uri.toString() }

internal fun Context.tryPersistAudio(raw: String): Boolean = try {
    persistRead(Uri.parse(raw))
    true
} catch (e: RuntimeException) {
    if (e is CancellationException) throw e
    Log.w("Library", "persist audio: " + e.javaClass.simpleName)
    false
}

/** Call only for a grant acquired by the current operation, never a pre-existing permission. */
internal fun Context.releaseAudioGrant(raw: String) {
    try {
        contentResolver.releasePersistableUriPermission(Uri.parse(raw), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (e: RuntimeException) {
        Log.w("Library", "release unused audio permission: " + e.javaClass.simpleName)
    }
}

internal fun Context.readableLocalAudio(raw: String, expected: LocalAudioVersion? = null): Boolean {
    if (!localContentUri(raw)) return false
    return try {
        contentResolver.openAssetFileDescriptor(Uri.parse(raw), "r")?.use {
            if (expected != null && expected != it.audioVersion())
                throw LocalSelectionError("授权期间文件已变化，请重新选择并核对")
            it.length != 0L
        } ?: false
    } catch (e: Exception) {
        if (e is CancellationException || e is LocalSelectionError) throw e
        // Unmounted storage, a stale MediaStore row and a revoked grant all allow reselection.
        false
    }
}

internal suspend fun Context.audioAliases(values: Collection<String>): Map<String, String> {
    val aliases = mutableMapOf<String, String>()
    for (raw in values.toSet()) {
        currentCoroutineContext().ensureActive()
        mappedDocument(raw)?.let { aliases[raw] = it }
    }
    return aliases
}

internal data class LocalReview(val original: Track, val inspected: InspectedAudio) {
    val candidate get() = inspected.song
}

/** Read through the temporary grant. A mismatch, cancellation or preview does not keep access. */
internal suspend fun Context.reviewAudio(db: Library, id: String, previous: String, uri: Uri): LocalReview =
    withContext(Dispatchers.IO) {
        val original = db.localTrack(id)?.takeIf { it.uri == previous }
            ?: throw LocalSelectionError("本地列表已变化，请重新选择")
        val inspected = inspectAudio(uri, verifyVersion = true)
        val aliases = audioAliases(db.localDocuments() + uri.toString())
        validateLocalTarget(db.localTracks(), original, inspected.song, aliases)
        LocalReview(original, inspected)
    }

/** Commit only what was previewed. Re-read both sides because a provider can replace or
 * unmount a document while the confirmation dialog is visible.
 */
internal suspend fun Context.restoreAudio(model: BrowseModel, review: LocalReview) = withContext(Dispatchers.IO) {
    val session = Catalog.active.value?.takeIf { it.owner == model.owner && it.login?.client === model.session }
        ?: throw CancellationException("Account changed")
    audioLinkWrites.withLock {
        if (!session.isCurrentSession()) throw CancellationException("Account changed")
        val raw = checkNotNull(review.candidate.uri)
        val inspected = inspectAudio(Uri.parse(raw), verifyVersion = true)
        requireSameAudio(review.inspected, inspected)
        val candidate = inspected.song
        val db = Catalog.db
        val aliases = audioAliases(db.localDocuments() + raw)
        validateLocalSelection(review.original, candidate, aliases)
        ensureActive()
        if (!session.isCurrentSession()) throw CancellationException("Account changed")
        val fresh = raw !in audioGrants() && tryPersistAudio(raw)
        var committed = false
        try {
            val broad = checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED
            if (!canReadImportedAudio(raw, audioGrants(), broad)) throw SecurityException()
            if (!readableLocalAudio(raw, inspected.version)) throw java.io.FileNotFoundException()
            ensureActive()
            withContext(NonCancellable) {
                db.relinkLocal(model.owner, review.original, candidate, aliases, session::isCurrentSession)
                committed = true
                refreshLocalArtwork()
                Catalog.localLyricsChanged(model.owner)
            }
        } finally {
            if (!committed && fresh) releaseAudioGrant(raw)
        }
    }
}
