package cn.flc.bk

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException

/** Ephemeral evidence for one review. A provider can serve a slice of a larger file.
 * Neither the descriptor nor the file-system identity is persisted, exported or logged.
 */
internal data class LocalAudioVersion(
    val device: Long, val inode: Long, val bytes: Long, val offset: Long, val length: Long,
    val modified: Long, val changed: Long, val modifiedNanos: Long, val changedNanos: Long
)

internal data class InspectedAudio(val song: Track, val version: LocalAudioVersion?)

/** Read descriptor metadata only. Pipes and providers without stable file IDs offer no
 * identity evidence. Android 8.0 exposes only the whole-second timestamp fields.
 */
internal fun AssetFileDescriptor.audioVersion(): LocalAudioVersion? {
    val stat = try {
        Os.fstat(fileDescriptor)
    } catch (error: ErrnoException) {
        Log.w("Library", "document stat: errno=" + error.errno)
        return null
    }
    if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_ino == 0L || stat.st_size <= 0L) return null
    val bytes = if (declaredLength < 0L) stat.st_size - startOffset else declaredLength
    if (startOffset < 0L || bytes <= 0L || bytes > stat.st_size - startOffset) return null
    return LocalAudioVersion(stat.st_dev, stat.st_ino, stat.st_size, startOffset, bytes,
        stat.st_mtime, stat.st_ctime,
        if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else 0L,
        if (Build.VERSION.SDK_INT >= 27) stat.st_ctim.tv_nsec else 0L)
}

/** Reject a new document behind an unchanged URI even if it exposes identical audio tags. */
internal fun requireSameAudio(before: InspectedAudio, after: InspectedAudio) {
    if (before != after) throw LocalSelectionError("文件或信息已变化，请重新选择并核对")
}

internal enum class GrantMatch { SAME, MISSING, REVIEW }

/** Only examine overlapping, previously granted documents. A provider can keep an old read
 * permission while replacing the document. A readable but ambiguous file needs explicit review.
 */
internal fun Context.compareAudioGrant(document: String, incoming: String): GrantMatch {
    if (!localContentUri(document) || !localContentUri(incoming)) return GrantMatch.REVIEW
    var opened = false
    return try {
        val original = contentResolver.openAssetFileDescriptor(Uri.parse(document), "r")?.use {
            if (it.length == 0L) return GrantMatch.MISSING
            opened = true
            it.audioVersion()
        } ?: return GrantMatch.REVIEW
        val incomingVersion = contentResolver.openAssetFileDescriptor(Uri.parse(incoming), "r")?.use { it.audioVersion() }
        if (original == incomingVersion) GrantMatch.SAME else GrantMatch.REVIEW
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        if (!opened && (error is SecurityException || error is java.io.FileNotFoundException)) {
            GrantMatch.MISSING
        } else {
            Log.w("Library", "grant comparison: " + error.javaClass.simpleName)
            GrantMatch.REVIEW
        }
    }
}
