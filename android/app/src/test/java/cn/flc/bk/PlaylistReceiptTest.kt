package cn.flc.bk

import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.nio.charset.CharacterCodingException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaylistReceiptTest {
    @get:Rule val temp = TemporaryFolder()
    private val proof = PlaylistCheck(ChangeType.DELETE, "17")

    @Test fun missingAndExplicitlyCompletedAreTheOnlyEmptyStates() {
        val file = File(temp.root, "journal")
        fun read() = readPlaylistReceipt(file) { file.inputStream() }
        assertNull(read())
        file.writeText(proof.encode())
        assertEquals(proof, read())
        file.writeBytes(byteArrayOf())
        assertNull(read())
        file.writeText(" ")
        assertThrows(IllegalArgumentException::class.java) { read() }
        assertEquals(" ", file.readText())
    }

    @Test fun aFailedOpenDoesNotForgetAnExistingFileOrItsBackup() {
        val file = File(temp.root, "journal")
        val backup = File(temp.root, "journal.bak")
        fun failedOpen() = readPlaylistReceipt(file) { throw FileNotFoundException() }
        backup.writeText(proof.encode())
        assertThrows(FileNotFoundException::class.java) { failedOpen() }
        assertEquals(proof.encode(), backup.readText())
        file.writeText(proof.encode())
        assertThrows(FileNotFoundException::class.java) { failedOpen() }
        assertEquals(proof.encode(), file.readText())
    }

    @Test fun malformedBytesAndOversizedFilesStayUntouched() {
        val file = File(temp.root, "journal")
        fun read() = readPlaylistReceipt(file) { file.inputStream() }
        val invalid = byteArrayOf(0xc2.toByte(), 0x20)
        file.writeBytes(invalid)
        assertThrows(CharacterCodingException::class.java) { read() }
        assertArrayEquals(invalid, file.readBytes())
        val size = 1024L * 1024 + 1
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        assertThrows(IllegalArgumentException::class.java) { read() }
        assertEquals(size, file.length())
    }

    @Test fun largestDirectoryEvidenceSetStillRoundTrips() {
        val file = File(temp.root, "journal")
        val existing = (1..30_000).mapTo(linkedSetOf()) { (9_000_000_000_000_000L + it).toString() }
        val create = PlaylistCheck(ChangeType.CREATE, "a".repeat(64), existing)
        file.writeText(create.encode())
        assertEquals(create, readPlaylistReceipt(file) { file.inputStream() })
    }
}
