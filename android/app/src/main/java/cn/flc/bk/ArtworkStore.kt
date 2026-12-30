package cn.flc.bk

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

private val digestName = Regex("[0-9a-f]{64}")
private val interruptedName = Regex("""image-[0-9]{1,20}\.partial""")
private const val LEGACY_SIGNATURE = 0x424b4301
private const val SIGNATURE = 0x424b4302
private val recordPrefixes = listOf(SIGNATURE, LEGACY_SIGNATURE).map { ByteBuffer.allocate(4).putInt(it).array() }
private const val LEGACY_HEADER_BYTES = 4 + 8 + 32
private const val HEADER_BYTES = LEGACY_HEADER_BYTES + 8
internal const val ARTWORK_OFFLINE_MS = 7 * 24 * 60 * 60 * 1000L
internal const val ARTWORK_LIMIT = 512 * 1024
internal const val ARTWORK_DISK_LIMIT = 32L * 1024 * 1024
private val allowedHosts = listOf("kgimg.com", "kugou.com", "kugou.net")

internal fun validArtworkOwner(owner: String) = owner == "guest" || digestName.matches(owner)
private fun digest(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
private fun hexDigest(data: ByteArray) = buildString(64) {
    val alphabet = "0123456789abcdef"
    for (b in digest(data)) {
        append(alphabet[(b.toInt() and 255) ushr 4])
        append(alphabet[b.toInt() and 15])
    }
}

/** Never use an externally supplied path as a cache filename. A signed request can display
 * its pixels once but cannot participate in any reusable cache, including the compressed LRU.
 */
internal data class ArtworkKey(val owner: String, val id: String, val persistent: Boolean) {
    init { require(validArtworkOwner(owner) && digestName.matches(id)) }
}

private fun remoteArtwork(url: String): URI? {
    if (url.length !in 1..4096 || '\\' in url) return null
    val uri = try { URI(url) } catch (_: java.net.URISyntaxException) { return null }
    val host = uri.host?.lowercase() ?: return null
    if (uri.scheme != "https" || uri.port != -1 || uri.userInfo != null || uri.fragment != null ||
        allowedHosts.none { host == it || host.endsWith(".$it") }) return null
    val path = uri.path ?: return null
    if (path.isBlank() || path.endsWith('/') || path.split('/').any { it == "." || it == ".." } ||
        path.any { it.isISOControl() || it == '\\' }) return null
    val image = path.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif")
    if (!image && ('.' in path.substringAfterLast('/') || host != "kgimg.com" && !host.endsWith(".kgimg.com"))) return null
    return uri
}

private val privateSegments = setOf(
    "token", "accesstoken", "signature", "sign", "signed", "sig", "auth", "authorization",
    "authkey", "accesskey", "key", "expire", "expiry", "expires", "credential"
)

/** Match the public catalogue's stable_image policy, including for an address that came
 * directly from a playlist. Never decode or strip a signed path to get a reusable key.
 */
private fun URI.stableImage(): Boolean {
    if (rawQuery != null || rawAuthority != host) return false
    if (rawPath.any { it !in '0'..'9' && it !in 'a'..'z' && it !in 'A'..'Z' && it !in "/-._~" }) return false
    return rawPath.drop(1).split('/').none { part ->
        part.isEmpty() || part.split('-', '_', '.', '~').any { it.lowercase() in privateSegments }
    }
}

/** Durable metadata may contain local document references and stable catalogue image URLs only.
 * Do not truncate query strings to invent a different public address.
 */
internal fun stableCover(value: String): String = when {
    value.isEmpty() || value.startsWith("content://") -> value
    remoteArtwork(value)?.stableImage() == true -> value
    else -> ""
}

internal fun artworkKey(owner: String, url: String): ArtworkKey? {
    if (!validArtworkOwner(owner)) return null
    val uri = remoteArtwork(url) ?: return null
    return ArtworkKey(owner, hexDigest(url.toByteArray()), uri.stableImage())
}

/** Keep existing URL-based keys unchanged. A discovered image must be findable offline
 * from the original (coverless) row without persisting a second URL or issuing a lookup.
 */
internal fun artworkKey(owner: String, source: CoverSource): ArtworkKey? = when (source) {
    is CoverSource.Address -> artworkKey(owner, source.url)
    is CoverSource.Recording -> if (!validArtworkOwner(owner)) null else source.song.catalogueRequest()?.let {
        ArtworkKey(owner, hexDigest("recording/${it.id}".toByteArray()), persistent = true)
    }
}

/** A response without a usable freshness lifetime can be displayed once, never reused. */
internal fun cacheDeadline(
    now: Long, forbidden: Boolean, maxAge: Int, expires: Long?, age: Long
): Long? {
    if (forbidden || age < 0 || maxAge < 0 && expires == null) return null
    var deadline = expires ?: Long.MAX_VALUE
    if (maxAge >= 0) {
        if (age >= maxAge) return null
        deadline = minOf(deadline, now + (maxAge - age) * 1000L)
    }
    return deadline.takeIf { it > now }
}

private fun withinOfflineWindow(now: Long, since: Long) =
    since > 0 && now >= since && now - since < ARTWORK_OFFLINE_MS

/** A zero offlineSince denies stale reuse. Reads, including offline reads, never renew it. */
internal data class StoredArtwork(val data: ByteArray, val expires: Long, val offlineSince: Long = 0L) {
    val sizeOnDisk get() = HEADER_BYTES + data.size

    fun reusable(now: Long, offline: Boolean): Boolean = expires > now ||
        offline && withinOfflineWindow(now, offlineSince)

    fun checksum(): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(ByteBuffer.allocate(16).putLong(expires).putLong(offlineSince).array())
        digest(data)
    }
}
internal data class ArtworkEntry(val key: ArtworkKey, val size: Long, val stamp: Long, val identity: Any? = null)
internal class ArtworkSpaceUnavailable : IOException("Insufficient space for the new cover")

/** A private collection of bounded pixel records. All methods are serialized by the caller.
 * The directory contains no request URLs, response headers, original file metadata or account IDs.
 */
internal class ArtworkStore(
    private val root: File,
    private val availableBytes: (File) -> Long = { it.usableSpace }
) {
    private fun folder(owner: String): File {
        require(validArtworkOwner(owner))
        val directory = File(root, owner)
        check(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(directory.toPath()))
        return directory
    }

    private fun file(key: ArtworkKey): File {
        require(key.persistent)
        return File(folder(key.owner), key.id)
    }

    private fun File.regular() = Files.isRegularFile(toPath(), LinkOption.NOFOLLOW_LINKS)

    /** Runs on the same serial dispatcher as put, before the first use of an owner. Only an
     * unpublished writer file with our name and a matching (possibly truncated) header is debris.
     */
    fun recover(owner: String, valid: () -> Boolean): Int {
        val directory = folder(owner)
        if (!directory.exists() || !valid()) return 0
        val files = directory.listFiles() ?: throw IOException("Artwork directory unavailable")
        var removed = 0
        for (file in files) {
            if (!interruptedName.matches(file.name) || !file.regular()) continue
            val size = file.length()
            if (size > HEADER_BYTES + ARTWORK_LIMIT) continue
            val prefix = ByteArray(minOf(size, 4L).toInt())
            if (prefix.isNotEmpty()) DataInputStream(file.inputStream()).use { it.readFully(prefix) }
            if (recordPrefixes.none { it.copyOf(prefix.size).contentEquals(prefix) }) continue
            if (!valid()) break
            if (Files.deleteIfExists(file.toPath())) removed++
        }
        return removed
    }

    /** Atomic replacement can publish a different record with the same length and millisecond
     * timestamp. Compare the file key, or the embedded checksum on providers without inode keys.
     */
    private fun entry(key: ArtworkKey, source: File): ArtworkEntry? {
        val attributes = try {
            Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null // The system can reclaim cache files while listing them.
        }
        if (!attributes.isRegularFile) return null
        val identity = attributes.fileKey() ?: run {
            val header = ByteArray(minOf(attributes.size(), HEADER_BYTES.toLong()).toInt())
            DataInputStream(source.inputStream()).use { it.readFully(header) }
            hexDigest(header)
        }
        return ArtworkEntry(key, attributes.size(), attributes.lastModifiedTime().toMillis(), identity)
    }

    fun list(owner: String): List<ArtworkEntry> {
        val directory = folder(owner)
        if (!directory.exists()) return emptyList()
        val files = directory.listFiles() ?: throw IOException("Artwork directory unavailable")
        return files.mapNotNull {
            if (!digestName.matches(it.name)) return@mapNotNull null
            entry(ArtworkKey(owner, it.name, true), it)
        }
    }

    private fun readRecord(source: File, now: Long, offline: () -> Boolean): StoredArtwork? {
        if (!source.regular()) return null
        val length = source.length()
        if (length <= LEGACY_HEADER_BYTES) return null
        return DataInputStream(source.inputStream().buffered()).use { input ->
            val version = input.readInt()
            val header = when (version) {
                LEGACY_SIGNATURE -> LEGACY_HEADER_BYTES
                SIGNATURE -> HEADER_BYTES
                else -> return@use null
            }
            if (length - header !in 1L..ARTWORK_LIMIT.toLong()) return@use null
            val deadline = input.readLong()
            // V1 has no receipt time or permission for stale reuse. Its mtime is only LRU data.
            if (version == LEGACY_SIGNATURE && deadline == Long.MAX_VALUE) return@use null
            val since = if (version == SIGNATURE) input.readLong() else 0L
            // A network-state query crosses into the system process. Only a stale, otherwise
            // eligible header needs it. Skip reading the payload if reuse is already impossible.
            if (deadline <= now && (!withinOfflineWindow(now, since) || !offline())) return@use null
            val hash = ByteArray(32).also { input.readFully(it) }
            val data = input.readImageBytes(ARTWORK_LIMIT)
            val record = StoredArtwork(data, deadline, since)
            if (data.isEmpty()) return@use null
            if (!hash.contentEquals(if (version == SIGNATURE) record.checksum() else digest(data))) return@use null
            record
        }
    }

    fun get(key: ArtworkKey, now: Long, offline: Boolean = false): StoredArtwork? = get(key, now) { offline }

    fun get(key: ArtworkKey, now: Long, offline: () -> Boolean): StoredArtwork? {
        if (!key.persistent) return null
        val source = file(key)
        val record = readRecord(source, now, offline) ?: return null
        // Avoid a metadata write on every recomposition or rapid scroll.
        if (source.lastModified() < now - 60_000L) source.setLastModified(now)
        return record
    }

    /** Write, close and verify the new record before atomically replacing any previous version. */
    fun put(key: ArtworkKey, value: StoredArtwork, now: Long, valid: () -> Boolean): Boolean {
        if (!key.persistent || !value.reusable(now, offline = true) || value.data.size !in 1..ARTWORK_LIMIT || !valid()) return false
        val target = file(key)
        val directory = folder(key.owner)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Artwork directory unavailable")
        // The existing file must stay intact until the replacement is synced and verified.
        // Never count its size as free storage or evict other usable entries to stage a write.
        if (availableBytes(directory) < value.sizeOnDisk) throw ArtworkSpaceUnavailable()
        val staging = File.createTempFile("image-", ".partial", directory)
        try {
            val stream = staging.outputStream()
            DataOutputStream(stream.buffered()).use {
                it.writeInt(SIGNATURE)
                it.writeLong(value.expires)
                it.writeLong(value.offlineSince)
                it.write(value.checksum())
                it.write(value.data)
                it.flush()
                stream.fd.sync()
            }
            val check = readRecord(staging, now) { true }
            if (check == null || !check.data.contentEquals(value.data) || check.expires != value.expires ||
                check.offlineSince != value.offlineSince) throw IOException("Cover verification failed")
            if (!valid()) return false
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
    }

    /** A successful new response can explicitly withdraw permission to reuse older pixels. */
    fun invalidate(key: ArtworkKey): Boolean {
        if (!key.persistent) return false
        val target = file(key)
        return target.regular() && Files.deleteIfExists(target.toPath())
    }

    /** Only remove records from this exact preview, never a new file or another user's entry. */
    fun remove(owner: String, row: ArtworkEntry): Boolean {
        if (row.key.owner != owner || !row.key.persistent) return false
        val target = file(row.key)
        if (entry(row.key, target) != row) return false
        return Files.deleteIfExists(target.toPath())
    }
}

/** Oldest inactive covers are reclaimable first. Active images may temporarily exceed the limit. */
internal fun removableArt(
    rows: List<ArtworkEntry>, keep: Set<ArtworkKey>, budget: Long = ARTWORK_DISK_LIMIT
): List<ArtworkEntry> {
    // Manual clear also owns zero-byte remnants. Their total size alone cannot select them.
    if (budget == 0L) return rows.filterNot { it.key in keep }.sortedBy { it.stamp }
    var used = rows.sumOf { it.size }
    if (used <= budget) return emptyList()
    return rows.sortedBy { it.stamp }.filter {
        val remove = used > budget && it.key !in keep
        if (remove) used -= it.size
        remove
    }
}
