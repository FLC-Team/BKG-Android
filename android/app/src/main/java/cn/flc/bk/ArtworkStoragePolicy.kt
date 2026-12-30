package cn.flc.bk

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/** Per-owner disk storage only. Damaged is a read-only state, never a setting to persist. */
internal data class ArtworkStoragePolicy(
    val enabled: Boolean = true, val limitMiB: Int = 32, val damaged: Boolean = false
) {
    companion object {
        val limits = listOf(8, 16, 32, 64)
    }

    init { require(limitMiB in limits) }
    val limitBytes get() = limitMiB * 1024L * 1024
}

internal enum class ArtworkDisposition { INVALIDATE, MEMORY_ONLY, STORE }

/** Disabling new writes does not revoke old files. A response that forbids reuse still does. */
internal fun StoredArtwork.disposition(now: Long, storage: ArtworkStorage?, permit: Any?) = when {
    !reusable(now, offline = true) -> ArtworkDisposition.INVALIDATE
    storage?.accepts(permit) == true -> ArtworkDisposition.STORE
    else -> ArtworkDisposition.MEMORY_ONLY
}

/** Only eight possible records. An unreadable file must not silently re-enable storage or
 * cause a destructive trim. A malformed record stays intact until the user explicitly repairs it.
 * Access is serialized with the cover files, but the system may evict only the covers.
 */
internal class ArtworkPolicyFile(noBackupDir: File, owner: String) {
    private val folder = File(noBackupDir, "bk-cover-policy-v1")
    private val file = File(folder, owner.also { require(validArtworkOwner(it)) })
    private val damaged = ArtworkStoragePolicy(enabled = false, limitMiB = 64, damaged = true)

    private fun ArtworkStoragePolicy.record() = "$enabled/$limitMiB".toByteArray()

    fun read(): ArtworkStoragePolicy {
        if (Files.isSymbolicLink(folder.toPath())) throw IOException("Invalid cover settings directory")
        if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return ArtworkStoragePolicy()
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("Invalid cover settings")
        val bytes = DataInputStream(file.inputStream()).use { input ->
            val length = file.length()
            if (length !in 6L..8L) return damaged
            ByteArray(length.toInt()).also { input.readFully(it) }
        }
        for (limit in ArtworkStoragePolicy.limits) {
            for (enabled in listOf(true, false)) {
                val policy = ArtworkStoragePolicy(enabled, limit)
                if (bytes.contentEquals(policy.record())) return policy
            }
        }
        return damaged
    }

    /** A stale window or previous login must not replace a newer preference. Sync the staging
     * file before the atomic rename, never truncate the last known-good settings in place.
     */
    fun publish(expected: ArtworkStoragePolicy, next: ArtworkStoragePolicy, valid: () -> Boolean): Boolean {
        if (next.damaged || !valid() || read() != expected) return false
        if (expected == next) return true
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot create cover settings directory")
        val staging = File(folder, file.name + ".next")
        if (Files.isRegularFile(staging.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.delete(staging.toPath())
        if (!staging.createNewFile()) throw IOException("Cannot prepare cover settings")
        try {
            staging.outputStream().use {
                it.write(next.record())
                it.fd.sync()
            }
            if (!valid()) return false
            Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
    }
}

/** One instance for the active owner on the serial file dispatcher. Never retain an account,
 * activity or player. A permit is captured before waiting for a shared request or image slot.
 */
internal class ArtworkStorage(val owner: String, noBackupDir: File) {
    private val file = ArtworkPolicyFile(noBackupDir, owner)
    var policy = file.read()
        private set
    var permit: Any? = if (policy.enabled) Any() else null
        private set
    var estimatedBytes: Long? = null
    private var waiting = emptySet<ArtworkKey>()
    private var shrinking = false
    private var failures = 0
    val trimFailed get() = failures > 0
    val retryDelayMs get() = when (failures) {
        1 -> 1_000L
        2 -> 4_000L
        else -> null
    }
    var interrupted = false
        private set
    val pending get() = shrinking || trimFailed

    fun accepts(ticket: Any?) = !trimFailed && ticket != null && ticket === permit
    fun awaiting(key: ArtworkKey) = !trimFailed && key in waiting
    fun released(keep: Set<ArtworkKey>) = !trimFailed && (interrupted || waiting.any { it !in keep })

    fun beginRetry() { failures = 0 }
    fun trimFailure() {
        failures = minOf(3, failures + 1)
        waiting = emptySet()
        interrupted = false
    }

    fun update(expected: ArtworkStoragePolicy, next: ArtworkStoragePolicy, valid: () -> Boolean): Boolean {
        if (expected != policy || !file.publish(expected, next, valid)) return false
        if (next.enabled != expected.enabled) permit = if (next.enabled) Any() else null
        if (next.limitMiB != expected.limitMiB) {
            waiting = emptySet()
            shrinking = false
            failures = 0
            interrupted = false
        }
        policy = next
        return true
    }

    /** Replacements may overestimate the size. Never evict on that estimate alone. */
    fun added(key: ArtworkKey, bytes: Int): Boolean {
        estimatedBytes = estimatedBytes?.plus(bytes)
        if (pending) {
            // Every remaining record was protected at the last scan. This writer still owns a
            // lease too, so wait for a release instead of rescanning for every incoming image.
            waiting = waiting + key
            return false
        }
        return (estimatedBytes ?: return true) > policy.limitBytes
    }

    /** Start pruning only over the limit. Once started, finish the same 7/8 target when
     * protected covers become available. Stop at the first failed identity check or IO error:
     * only a new directory listing can establish which records may still be reclaimed.
     */
    fun trim(
        disk: ArtworkStore, keep: Set<ArtworkKey>, valid: () -> Boolean,
        remove: (String, ArtworkEntry) -> Boolean = disk::remove, removed: (ArtworkKey) -> Unit
    ) {
        if (policy.damaged) return
        var complete = false
        try {
            val rows = disk.list(owner)
            var used = rows.sumOf { it.size }
            estimatedBytes = used
            val target = policy.limitBytes * 7 / 8
            if (used > policy.limitBytes) shrinking = true
            interrupted = false
            waiting = emptySet()
            if (shrinking) {
                for (entry in removableArt(rows, keep, target)) {
                    if (!valid()) {
                        interrupted = true
                        break
                    }
                    if (!remove(owner, entry)) return
                    used -= entry.size
                    estimatedBytes = used
                    removed(entry.key)
                }
                shrinking = used > target
                if (shrinking) waiting = rows.mapNotNullTo(mutableSetOf()) { it.key.takeIf(keep::contains) }
            }
            complete = true
        } finally {
            if (complete) failures = 0 else trimFailure()
        }
    }
}
