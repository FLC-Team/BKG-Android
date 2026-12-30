package cn.flc.bk

import org.junit.Assert.*
import org.junit.Test

class LocalIndexStoreTest {
    private val owner = "ab".repeat(32)
    private val row = LocalIndexEntry(
        owner, "local:content://example.documents/document/folder%2Fone",
        "cd".repeat(16), "ef".repeat(32), 4_294_967_297L
    )

    @Test fun validRowsKeepDistinctFilesAndExactLongSizes() {
        validateLocalIndex(owner, listOf(row, row.copy(localId = "local:content://media/external/audio/media/2")))
        validateLocalIndex("guest", listOf(row.copy(owner = "guest")))
        validateLocalIndex(owner, emptyList())
        assertEquals(4_294_967_297L, row.bytes)
    }

    @Test fun invalidAccountsDuplicateIdsAndMixedOwnerBatchesCannotReplaceAnIndex() {
        for (invalid in listOf("", " guest", "Guest", "123", owner.uppercase(), owner.drop(1), owner + "0")) {
            assertThrows(IllegalArgumentException::class.java) { validateLocalIndex(invalid, emptyList()) }
        }
        assertThrows(IllegalArgumentException::class.java) { validateLocalIndex(owner, listOf(row, row.copy(bytes = 1))) }
        assertThrows(IllegalArgumentException::class.java) {
            validateLocalIndex(owner, listOf(row, row.copy(owner = "guest", localId = "local:content://sample/2")))
        }
    }

    @Test fun onlyLocalIdsCanonicalFingerprintsAndPositiveSizesAreAccepted() {
        val malformed = listOf(
            row.copy(bytes = 0), row.copy(bytes = -1),
            row.copy(hash = row.hash.uppercase()), row.copy(hash = row.hash + "a"),
            row.copy(hash = row.hash.drop(1)), row.copy(hash = "g".repeat(32)),
            row.copy(digest = row.digest.uppercase()), row.copy(digest = row.digest.drop(1)),
            row.copy(digest = row.digest + "0"), row.copy(digest = "q".repeat(64))
        ) + listOf(
            "", "kg:1", "cloud:1:2", "local:file:///tmp/test", "content://media/external/file/1",
            "local:content://", "local:content://example/1?token=sample", "local:content://1@example/1"
        ).map { row.copy(localId = it) }
        for (invalid in malformed) {
            assertThrows(IllegalArgumentException::class.java) { validateLocalIndex(owner, listOf(invalid)) }
        }
    }

    @Test fun printingARowNeverExposesAnIdentifierOrFilePath() {
        val rendered = row.toString()
        for (field in listOf(owner, "content://", row.localId, row.hash, row.digest, row.bytes.toString())) {
            assertFalse(rendered.contains(field))
        }
    }
}
