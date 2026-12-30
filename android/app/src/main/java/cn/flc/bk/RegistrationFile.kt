package cn.flc.bk

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import javax.crypto.SecretKey

/** Installation metadata is not an account credential. It must survive logout, but must
 * never be copied with a theme or preference backup. Serialized by DeviceRegistration.
 */
internal class RegistrationFile(
    private val root: File,
    private val key: (Boolean) -> SecretKey = { create -> recordKey(RecordPurpose.INSTALLATION, create) }
) {
    private val path = File(root, "installation.v1")
    private val file = AtomicFile(path)

    /** An absent key or damaged record is not a new installation. Only a genuinely missing
     * file permits a fresh registration. Bound the read even if the file is corrupt.
     */
    fun read(): ByteArray? {
        val stream = try {
            file.openRead()
        } catch (e: FileNotFoundException) {
            if (root.canRead() && listOf(path, File(root, "installation.v1.bak")).all {
                    Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS)
                }) return null
            throw e
        }
        val encrypted = stream.use {
            val size = it.channel.size()
            require(size in 1L..(DEVICE_RECORD_LIMIT.toLong() + RECORD_OVERHEAD))
            val bytes = ByteArray(size.toInt())
            java.io.DataInputStream(it).readFully(bytes)
            check(it.read() < 0)
            bytes
        }
        return openSession(encrypted, key(false), RecordPurpose.INSTALLATION)
    }

    /** A previous save might have finished just before verification failed. Reuse that file
     * when it decrypts to the exact reply. Never overwrite a different or unreadable record.
     */
    fun save(record: ByteArray) {
        require(record.size in 1..DEVICE_RECORD_LIMIT)
        read()?.let { existing ->
            try {
                check(existing.contentEquals(record))
                return
            } finally { existing.fill(0) }
        }
        val encrypted = sealSession(record, key(true), RecordPurpose.INSTALLATION)
        val output = file.startWrite()
        try {
            output.write(encrypted)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
        val saved = read() ?: throw IOException("Registration write incomplete")
        try {
            if (!saved.contentEquals(record)) throw IOException("Registration readback mismatch")
        } finally { saved.fill(0) }
    }
}
