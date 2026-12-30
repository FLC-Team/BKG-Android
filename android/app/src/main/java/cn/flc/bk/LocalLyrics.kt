package cn.flc.bk

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val STORAGE = "com.android.externalstorage.documents"
private const val FOLDER_SUFFIX = ":local-lyric-folders.v1"
private const val OWNED = "local-lyric-folder-grants.v1"
private val folderWrites = Mutex()

private fun String.validPart() = isNotBlank() && this != "." && this != ".." &&
    none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

internal fun validLyricFolder(id: String): Boolean {
    val volume = id.substringBefore(':')
    val path = id.substringAfter(':', "")
    return volume.validPart() && path.split('/').all { it.validPart() }
}

/** ExternalStorageProvider document IDs are volume-qualified. Never match using ID3 text or a bare name. */
@ConsistentCopyVisibility
internal data class LocalLyricLocation private constructor(val folder: String, val stem: String) {
    fun matches(id: String, displayName: String): Boolean {
        if (!displayName.validPart() || id != "$folder/$displayName") return false
        return displayName.substringAfterLast('.', "").equals("lrc", ignoreCase = true) &&
            displayName.substringBeforeLast('.') == stem
    }

    companion object {
        fun document(id: String): LocalLyricLocation? {
            val folder = id.substringBeforeLast('/', "")
            val filename = id.substringAfterLast('/')
            val stem = filename.substringBeforeLast('.', "")
            if (!validLyricFolder(folder) || !filename.validPart() || stem.isBlank() || filename.endsWith('.')) return null
            return LocalLyricLocation(folder, stem)
        }

        fun media(volume: String, path: String, name: String, folders: List<String>): LocalLyricLocation? {
            if (!name.validPart() || !volume.validPart()) return null
            val storage = if (volume == "external_primary") "primary" else volume
            val parent = path.removeSuffix("/")
            val folder = folders.singleOrNull {
                it.substringBefore(':').equals(storage, ignoreCase = true) && it.substringAfter(':', "") == parent
            } ?: return null
            return document("$folder/$name")
        }
    }
}

internal fun Uri.lyricFolderId(): String {
    require(scheme == "content" && authority == STORAGE && DocumentsContract.isTreeUri(this))
    val id = DocumentsContract.getTreeDocumentId(this)
    require(validLyricFolder(id))
    return id
}

internal fun localFolderKey(owner: String) = owner + FOLDER_SUFFIX

internal fun lyricFolders(owner: String): Set<String> =
    Catalog.prefs.getStringSet(localFolderKey(owner), emptySet()).orEmpty().toSet()

/** A tree grant is application-wide. Revoke only grants added here and unused by every other account. */
private fun Context.releaseFolder(uri: Uri) {
    try {
        contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (e: RuntimeException) {
        Log.w("LocalLyrics", "release: " + e.javaClass.simpleName)
    }
}

internal suspend fun Context.updateLyricFolder(model: BrowseModel, uri: Uri, add: Boolean) =
    withContext(Dispatchers.IO) {
        folderWrites.withLock {
            fun checkSession() {
                if (model.owner != Catalog.owner || model.session !== Account.client) {
                    throw CancellationException("Account changed")
                }
            }
            checkSession()
            val prefs = Catalog.prefs
            val key = localFolderKey(model.owner)
            val old = lyricFolders(model.owner)
            val owned = prefs.getStringSet(OWNED, emptySet()).orEmpty().toSet()
            val raw = uri.toString()
            val fresh = add && contentResolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }
            val release = !add && raw in owned && prefs.all.none { (name, value) ->
                name != key && name.endsWith(FOLDER_SUFFIX) && value is Set<*> && raw in value
            }
            val grants = when {
                fresh -> owned + raw
                release -> owned - raw
                else -> owned
            }
            if (add) {
                uri.lyricFolderId()
                if (fresh) persistRead(uri)
            }
            try {
                currentCoroutineContext().ensureActive()
                checkSession()
                val next = if (add) old + raw else old - raw
                if (!prefs.edit().putStringSet(key, next).putStringSet(OWNED, grants).commit()) {
                    if (!prefs.edit().putStringSet(key, old).putStringSet(OWNED, owned).commit()) {
                        Log.w("LocalLyrics", "folder rollback failed")
                    }
                    error("Unable to save folder")
                }
            } catch (e: Exception) {
                if (fresh) releaseFolder(uri)
                throw e
            }
            if (release) releaseFolder(uri)
            Catalog.localLyricsChanged(model.owner)
        }
    }

/** MediaStore is consulted only with audio read permission. No lyric is ever opened through a raw path. */
@Suppress("DEPRECATION")
private fun Context.mediaLocation(media: Uri, folders: List<String>): LocalLyricLocation? {
    if (checkSelfPermission(audioPermission) != PackageManager.PERMISSION_GRANTED) return null
    val columns = if (Build.VERSION.SDK_INT >= 29) arrayOf(
        MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.RELATIVE_PATH, OpenableColumns.DISPLAY_NAME
    ) else arrayOf(MediaStore.MediaColumns.DATA)
    return contentResolver.query(media, columns, null, null, null)?.use { row ->
        if (!row.moveToFirst()) return@use null
        if (Build.VERSION.SDK_INT >= 29) {
            LocalLyricLocation.media(row.getString(0).orEmpty(), row.getString(1).orEmpty(), row.getString(2).orEmpty(), folders)
        } else {
            val root = Environment.getExternalStorageDirectory().absolutePath + "/"
            val path = row.getString(0).orEmpty()
            if (path.startsWith(root)) LocalLyricLocation.document("primary:" + path.removePrefix(root)) else null
        }
    }
}

/** For a numeric media-document grant without broad read permission, require an exact system mapping. */
private suspend fun Context.documentLocation(
    audio: Uri, alias: String, folders: Map<String, Uri>
): LocalLyricLocation? {
    if (Build.VERSION.SDK_INT < 29) return null
    val name = contentResolver.query(audio, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return null
    if (!name.validPart()) return null
    val locations = mutableListOf<LocalLyricLocation>()
    for ((folder, tree) in folders) {
        currentCoroutineContext().ensureActive()
        val candidate = DocumentsContract.buildDocumentUriUsingTree(tree, "$folder/$name")
        val mapped = try {
            MediaStore.getMediaUri(this, candidate)
        } catch (e: RuntimeException) {
            if (e is CancellationException) throw e
            // A chosen directory with no corresponding audio document is not evidence of a match.
            null
        }
        if (mapped != null && mediaAlias(mapped.toString()) == alias) {
            LocalLyricLocation.document("$folder/$name")?.let(locations::add)
        }
    }
    return locations.singleOrNull()
}

/** Look only at direct children of the exact granted tree. Ambiguous .lrc/.LRC pairs require selection. */
internal suspend fun Context.findLocalLyrics(owner: String, track: Track): Uri? {
    val raw = track.uri ?: return null
    val allowed = lyricFolders(owner)
    if (allowed.isEmpty()) return null
    val audio = Uri.parse(raw)
    if (audio.scheme != "content") return null
    val folders = contentResolver.persistedUriPermissions.asSequence()
        .filter { it.isReadPermission && it.uri.toString() in allowed }
        .map { it.uri }.associateBy { it.lyricFolderId() }
    if (folders.isEmpty()) throw SecurityException("No readable lyric folders")
    val location = if (audio.authority == STORAGE && DocumentsContract.isDocumentUri(this, audio)) {
        LocalLyricLocation.document(DocumentsContract.getDocumentId(audio))
    } else {
        val alias = mediaAlias(raw) ?: return null
        mediaLocation(Uri.parse(alias), folders.keys.toList()) ?: documentLocation(audio, alias, folders)
    } ?: return null
    val tree = folders[location.folder] ?: return null
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, location.folder)
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    val rows = contentResolver.query(children, columns, null, null, null) ?: return null
    var match: Uri? = null
    rows.use { row ->
        while (row.moveToNext()) {
            currentCoroutineContext().ensureActive()
            val id = row.getString(0).orEmpty()
            if (row.getString(2) == Document.MIME_TYPE_DIR || !location.matches(id, row.getString(1).orEmpty())) continue
            if (match != null) return null
            match = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        }
    }
    return match
}
