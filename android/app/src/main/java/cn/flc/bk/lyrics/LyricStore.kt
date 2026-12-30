package cn.flc.bk.lyrics

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

private const val FORMAT = "BK-LYRICS-1"
private const val ONLINE_FORMAT = "BK-LYRICS-2"
private const val MAX_RECORD_BYTES = MAX_LYRIC_BOOK_BYTES + 128 * 1024
private fun validId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

/**
 * One app-private, checksummed file per account and recording. Entries store bounded UTF-8 blobs,
 * so no paths, input file names or document IDs are used to address files on disk.
 */
internal class LyricStore(directory: File, owner: String, recording: String) {
    companion object {
        private fun root(directory: File) = File(directory, "lyric-library")

        /** A name alone proves no ownership. Callers intersect it with this owner's known recordings. */
        fun keys(directory: File): Set<String> {
            val root = root(directory)
            if (Files.notExists(root.toPath())) return emptySet()
            val names = root.list() ?: throw IOException("Cannot list local lyrics")
            return names.asSequence().filter { it.length == 68 && it.endsWith(".bkl") }
                .map { it.removeSuffix(".bkl") }.toSet()
        }
    }

    private val root = root(directory)
    val key = lyricDigest(("${owner.length}:$owner$recording").toByteArray())
    private val file = File(root, "$key.bkl")

    fun read(linked: Boolean): LyricBook {
        if (Files.notExists(file.toPath())) return LyricBook(key, linked)
        try {
            require(file.length() in 1..MAX_RECORD_BYTES.toLong())
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).buffered().use { raw ->
                val checked = DigestInputStream(raw, digest)
                val input = DataInputStream(checked)
                val format = input.readUTF()
                require((format == FORMAT || format == ONLINE_FORMAT) && input.readUTF() == key)
                val revision = input.readUTF().also { require(validId(it)) }
                val hasLink = input.readBoolean()
                val selected = input.readUTF()
                val count = input.readInt().also { require(it in 0..MAX_LYRIC_VERSIONS) }
                val ids = hashSetOf<String>()
                var total = 0
                val versions = List(count) {
                    val id = input.readUTF().also { require(validId(it) && ids.add(it)) }
                    val label = input.readUTF().also { require(it == lyricLabel(it)) }
                    val edited = input.readBoolean()
                    val reset = input.readBoolean()
                    val online = if (format == ONLINE_FORMAT) input.readUTF() else ""
                    require(online.isEmpty() || (!edited && !reset && validOnlineId(online)))
                    val firstOnline = online.isNotEmpty() && input.readBoolean()
                    val size = input.readInt().also { require(it in 1..MAX_LYRIC_BYTES) }
                    total += size
                    require(total <= MAX_LYRIC_BOOK_BYTES)
                    val bytes = ByteArray(size)
                    input.readFully(bytes)
                    LyricVersion(id, label, edited, reset, bytes, online, firstOnline)
                }
                checked.on(false)
                val expected = ByteArray(32)
                input.readFully(expected)
                require(input.read() == -1 && digest.digest().contentEquals(expected))
                return LyricBook(key, hasLink, selected, versions, revision).also { require(it.contains(selected)) }
            }
        } catch (e: IOException) {
            throw LyricProblem("无法读取歌词版本，已保留原文件", e)
        } catch (e: IllegalArgumentException) {
            throw LyricProblem("歌词版本数据不完整，已保留原文件", e)
        }
    }

    /** Hold the library mutex through read, transform and publication. Re-check intent before the rename. */
    fun write(next: LyricBook, verify: () -> Unit): LyricBook {
        require(next.key == key && next.contains(next.selected))
        val updated = next.copy(revision = UUID.randomUUID().toString())
        verify()
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Cannot create lyric directory")
        val temp = File.createTempFile("lyrics-", ".tmp", root)
        try {
            FileOutputStream(temp).use { fileOut ->
                val digest = MessageDigest.getInstance("SHA-256")
                val checked = DigestOutputStream(fileOut.buffered(), digest)
                val output = DataOutputStream(checked)
                val online = updated.latestOnline != null
                output.writeUTF(if (online) ONLINE_FORMAT else FORMAT)
                output.writeUTF(key)
                output.writeUTF(updated.revision)
                output.writeBoolean(updated.linked)
                output.writeUTF(updated.selected)
                output.writeInt(updated.versions.size)
                for (item in updated.versions) {
                    output.writeUTF(item.id)
                    output.writeUTF(item.label)
                    output.writeBoolean(item.edited)
                    output.writeBoolean(item.languageReset)
                    if (online) output.writeUTF(item.onlineId)
                    if (item.onlineId.isNotEmpty()) output.writeBoolean(item.firstOnline)
                    output.writeInt(item.content.size)
                    output.write(item.content)
                }
                checked.on(false)
                output.write(digest.digest())
                output.flush()
                fileOut.fd.sync()
            }
            checkLyric(temp.length() in 1..MAX_RECORD_BYTES.toLong()) { "无法完整保存歌词版本" }
            verify()
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return updated
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}
