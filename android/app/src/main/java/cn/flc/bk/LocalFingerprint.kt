package cn.flc.bk

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Process
import android.system.Os
import cn.flc.bk.player.Track
import cn.flc.bk.player.preloadsLocally
import java.net.URI
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** MD5 is the desktop catalogue's file identifier. Compare the SHA-256 digest and byte
 * count against this installation's index as well before using a previous match.
 */
internal data class LocalFingerprint(val hash: String, val digest: String, val bytes: Long) {
    override fun toString() = "LocalFingerprint(redacted)"
}

internal const val LOCAL_FINGERPRINT_LIMIT = 512L * 1024 * 1024
private const val DOCUMENT = "content://com.android.externalstorage.documents/document/"
private val localVolume = Regex(
    """(?:primary|[a-fA-F0-9]{4}-[a-fA-F0-9]{4}|[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12})"""
)

/** Reject arbitrary providers, picker proxies and non-audio collections before calling
 * ContentResolver. A reselected document may legitimately differ from the old row ID.
 */
internal fun Track.fingerprintUri(): String? {
    if (!localReference() || !preloadsLocally()) return null
    val raw = uri ?: return null
    if (mediaAlias(raw) != null) return raw
    if (!raw.startsWith(DOCUMENT) || '/' in raw.substring(DOCUMENT.length)) return null
    val document = URI(raw).path.removePrefix("/document/")
    val relative = document.substringAfter(':', "")
    if (!localVolume.matches(document.substringBefore(':')) || ':' in relative || '\uFFFD' in relative ||
        relative.split('/').any { it.isBlank() || it == "." || it == ".." }) return null
    return raw
}

private fun MessageDigest.hexDigest() = buildString {
    for (byte in digest()) {
        append(Character.forDigit((byte.toInt() ushr 4) and 15, 16))
        append(Character.forDigit(byte.toInt() and 15, 16))
    }
}

/** Hash exactly the exposed slice in one pass. Short reads may make progress, but EOF,
 * stalls and invalid ranges never produce a partial fingerprint.
 */
internal fun fingerprintRange(
    version: LocalAudioVersion,
    checkActive: () -> Unit,
    read: (ByteArray, Int, Long) -> Int
): LocalFingerprint? {
    checkActive()
    if (version.length !in 1L..LOCAL_FINGERPRINT_LIMIT || version.bytes < version.length ||
        version.offset !in 0L..(version.bytes - version.length)) return null
    val catalogue = MessageDigest.getInstance("MD5")
    val integrity = MessageDigest.getInstance("SHA-256")
    val block = ByteArray(minOf(65536L, version.length).toInt())
    var consumed = 0L
    while (consumed < version.length) {
        checkActive()
        val limit = minOf(block.size.toLong(), version.length - consumed).toInt()
        val count = read(block, limit, version.offset + consumed)
        if (count !in 1..limit) return null
        catalogue.update(block, 0, count)
        integrity.update(block, 0, count)
        consumed += count
    }
    checkActive()
    return LocalFingerprint(catalogue.hexDigest(), integrity.hexDigest(), consumed)
}

/** Positional reads leave a provider's descriptor position alone, including on API 26.
 * Keep both stat checks inside the lifetime of that exact descriptor.
 */
internal fun AssetFileDescriptor.fingerprintAudio(checkActive: () -> Unit): Pair<LocalAudioVersion, LocalFingerprint>? {
    val before = audioVersion() ?: return null
    val result = fingerprintRange(before, checkActive) { block, limit, offset ->
        Os.pread(fileDescriptor, block, 0, limit, offset)
    } ?: return null
    return if (audioVersion() == before) before to result else null
}

/** The open can block before the first read. Propagate cancellation to the provider and
 * close the descriptor here so a cancelled continuation never owns an unclosed handle.
 */
internal suspend fun <T> ContentResolver.withLocalAudioFile(
    uri: Uri, inspect: (AssetFileDescriptor) -> T?
): T? = suspendCancellableCoroutine { result ->
    val signal = CancellationSignal()
    result.invokeOnCancellation { signal.cancel() }
    val value = try {
        result.context.ensureActive()
        openAssetFileDescriptor(uri, "r", signal)?.use {
            result.context.ensureActive()
            inspect(it)
        }
    } catch (error: Exception) {
        result.resumeWithException(error)
        return@suspendCancellableCoroutine
    }
    result.resume(value)
}

private fun Context.authorizedForFingerprint(uri: Uri): Boolean {
    if (uri.authority == "media" && checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED) return true
    return checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
        PackageManager.PERMISSION_GRANTED && contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri == uri }
}

/** Used only for explicit indexing and playback verification. A changed URI target,
 * revoked permission or unreadable file is a miss. Never take a new grant or copy audio.
 */
internal suspend fun Context.localFingerprint(track: Track): LocalFingerprint? = withContext(Dispatchers.IO) {
    ensureActive()
    val raw = track.fingerprintUri() ?: return@withContext null
    val uri = Uri.parse(raw)
    try {
        if (!authorizedForFingerprint(uri)) return@withContext null
        val type = contentResolver.getType(uri)?.substringBefore(';')?.trim().orEmpty()
        if (!type.startsWith("audio/", ignoreCase = true) && !type.equals("application/ogg", ignoreCase = true))
            return@withContext null
        ensureActive()
        val (version, fingerprint) = contentResolver.withLocalAudioFile(uri) { file ->
            file.fingerprintAudio { ensureActive() }
        } ?: return@withContext null
        ensureActive()
        // Replacing a directory entry does not necessarily modify the already open inode.
        if (!authorizedForFingerprint(uri)) return@withContext null
        val reopened = contentResolver.withLocalAudioFile(uri) { it.audioVersion() }
        ensureActive()
        fingerprint.takeIf { reopened == version && authorizedForFingerprint(uri) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Missing, moved, revoked and unsupported descriptors all leave direct local playback unchanged.
        ensureActive()
        null
    }
}
