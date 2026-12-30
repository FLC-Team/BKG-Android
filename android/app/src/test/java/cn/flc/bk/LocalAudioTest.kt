package cn.flc.bk

import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class LocalAudioTest {
    private val store = "content://media/external/audio/media/59"
    private val document = "content://com.android.providers.media.documents/document/audio%3A59"
    private val other = "content://com.android.externalstorage.documents/document/primary%3AMusic%2Fexample.wav"

    private fun song(uri: String) = Track("local:$uri", "同名文件", "歌手", durationMs = 9_000, uri = uri)

    @Test fun identityRequiresAnActualSystemMapping() {
        assertEquals(store, mediaAlias(document))
        assertEquals(store, mediaAlias("content://media/external_primary/file/59"))
        assertEquals(store, mediaAlias("content://media/external_primary/audio/media/59"))
        assertNull(mediaAlias("content://com.example.files/document/audio%3A59"))
        assertNull(mediaAlias("content://media/internal/audio/media/59"))
        assertNull(mediaAlias("content://media/external/images/media/59"))
        assertNull(mediaAlias("content://media/external/audio/media/59?token=example"))
        assertNull(mediaAlias(other))
        val distinct = localUpdate(emptyList(), listOf(song(other), song(store)), emptyMap(), setOf(other))
        assertEquals(2, distinct.added)
        assertEquals(2, distinct.tracks.size)
    }

    @Test fun directSelectionThenScanRetainsTheDurableReadGrant() {
        val selected = localUpdate(emptyList(), listOf(song(document)), emptyMap(), setOf(document))
        assertEquals(1, selected.added)
        assertEquals(song(store).id, selected.tracks.single().id)
        assertEquals(document, selected.tracks.single().uri)
        val scan = localUpdate(selected.tracks, listOf(song(store)), emptyMap(), setOf(document))
        assertEquals(selected.tracks, scan.tracks)
        assertEquals(0, scan.added)
        assertTrue(scan.obsolete.isEmpty())
    }

    @Test fun mediaScanThenSafThenRevocationKeepsOneStableIdentity() {
        val picked = localUpdate(listOf(song(store)), listOf(song(other)), mapOf(other to store), setOf(other))
        assertEquals(song(store).id, picked.tracks.single().id)
        assertEquals(other, picked.tracks.single().uri)
        val lostGrant = localUpdate(picked.tracks, listOf(song(store)), emptyMap(), emptySet())
        assertEquals(0, lostGrant.added)
        assertEquals(song(store), lostGrant.tracks.single())
    }

    @Test fun onlyConfirmedDuplicateRowsAreCollapsedDuringARescan() {
        val legacy = listOf(song(document), song(store), song(other))
        val result = localUpdate(legacy, listOf(song(store)), emptyMap(), setOf(document))
        assertEquals(0, result.added)
        assertEquals(song(store).id, result.tracks.single().id)
        assertEquals(document, result.tracks.single().uri)
        assertEquals(listOf(song(document).id), result.obsolete)
        assertFalse(song(other).id in result.obsolete)
    }

    @Test fun legacyDocumentIdentitySurvivesTheFirstMappedRescan() {
        val legacy = song(document)
        val scan = localUpdate(listOf(legacy), listOf(song(store)), emptyMap(), setOf(document))
        assertEquals(legacy, scan.tracks.single())
        assertTrue(scan.obsolete.isEmpty())
        val group = localUpdate(scan.tracks, listOf(song(document), song(store)), emptyMap(), setOf(document))
        assertEquals(0, group.added)
        assertEquals(listOf(legacy), group.tracks)
    }

    @Test fun duplicateInputIsNeverReportedAsUnreadable() {
        val batch = LocalImport(listOf(song(document), song(document), song(store)))
        val result = localUpdate(emptyList(), batch.tracks, emptyMap(), setOf(document))
        assertEquals(1, result.added)
        assertEquals(1, result.tracks.size)
        assertFalse(batch.message(1, 1).contains("无法读取"))
        val failure = LocalImport(emptyList(), denied = 1, failed = 2).message(0, 0)
        assertTrue(failure.contains("1 个文件没有长期读取权限"))
        assertTrue(failure.contains("2 个文件无法读取"))
        assertFalse(failure.contains("已读取"))
    }

    @Test fun reselectingAnUnmappedDocumentMatchesItsOwnLegacyIdentity() {
        val legacy = song(store).copy(id = song(other).id)
        val reselected = localUpdate(listOf(legacy), listOf(song(other)), emptyMap(), setOf(other))
        assertEquals(0, reselected.added)
        assertEquals(song(other), reselected.tracks.single())
    }

    @Test fun reindexedDocumentCannotOverwriteAnUnrelatedMediaRow() {
        val prior = song(other).copy(id = song(store).id)
        val newStore = "content://media/external/audio/media/105"
        val scan = localUpdate(listOf(prior), listOf(song(store), song(newStore)),
            mapOf(other to newStore), setOf(other))
        assertEquals(1, scan.added)
        assertEquals(listOf(song(store), song(other).copy(id = song(newStore).id)), scan.tracks)
    }

    @Test fun aSingleOldIdCannotStealAReindexedDocumentsStableLinkEvenWithIdenticalTags() {
        val old = song(other).copy(id = song(store).id)
        val moved = "content://media/external/audio/media/105"
        for (batch in listOf(listOf(song(store)), listOf(song(store), song(moved).copy(title = "不符")))) {
            val update = localUpdate(listOf(old), batch, mapOf(other to moved), setOf(other))
            assertTrue(update.tracks.isEmpty())
            assertTrue(update.obsolete.isEmpty())
            assertEquals(0, update.added)
            assertEquals(batch.size, update.conflicts)
        }
    }

    @Test fun unknownTagsNeverEraseExistingMetadataOrConcealABatchConflict() {
        val known = song(store).copy(album = "原专辑")
        val partial = song(document).copy(title = "本地音乐", artist = "", album = "<unknown>", durationMs = 0)
        val restored = localUpdate(listOf(known), listOf(partial), emptyMap(), setOf(document))
        assertEquals(known.copy(uri = document), restored.tracks.single())
        val inconsistent = listOf(partial, known, song(document).copy(album = "另一个版本"))
        for (batch in listOf(inconsistent, inconsistent.reversed())) {
            val update = localUpdate(emptyList(), batch, emptyMap(), setOf(document))
            assertEquals(1, update.conflicts)
            assertTrue(update.tracks.isEmpty())
            assertTrue(update.obsolete.isEmpty())
        }
    }

    @Test fun aliasesCompareEntireDurationRangeAndKeepIndependentFiles() {
        val middle = song(store)
        val short = song(document).copy(durationMs = middle.durationMs - 750)
        val long = song("content://media/external_primary/file/59").copy(durationMs = middle.durationMs + 750)
        val distinct = song(other)
        val update = localUpdate(emptyList(), listOf(middle, short, long, distinct), emptyMap(), setOf(document, other))
        assertEquals(listOf(distinct), update.tracks)
        assertEquals(1, update.conflicts)
        assertEquals(1, update.added)
        assertTrue(LocalImport(update.tracks).message(1, 1, 1).contains("重新选择核对"))
    }

    @Test fun onlyThePlatformMayResolveAnExternalStorageOrDownloadsDocument() {
        val downloads = "content://com.android.providers.downloads.documents/document/59"
        assertNull(mediaAlias(downloads))
        assertFalse(canMapAudioDocument(downloads, 29))
        assertTrue(canMapAudioDocument(downloads, 30))
        assertFalse(canMapAudioDocument(other, 28))
        assertTrue(canMapAudioDocument(other, 29))
        assertFalse(canMapAudioDocument(downloads.replace("documents/", "documents.fake/"), 35))
        assertFalse(canMapAudioDocument("$downloads?token=fake", 35))
        assertEquals(2, localUpdate(emptyList(), listOf(song(store), song(downloads)),
            emptyMap(), setOf(downloads)).added)
        assertEquals(1, localUpdate(emptyList(), listOf(song(store), song(downloads)),
            mapOf(downloads to store), setOf(downloads)).added)
    }

    @Test fun aBroadReadGrantNeverSubstitutesForDocumentAccess() {
        assertTrue(canReadImportedAudio(store, emptySet(), true))
        assertFalse(canReadImportedAudio(store, emptySet(), false))
        for (raw in listOf(other, document, "content://example/audio/59")) {
            assertFalse(canReadImportedAudio(raw, emptySet(), true))
            assertTrue(canReadImportedAudio(raw, setOf(raw), false))
        }
        assertFalse(canReadImportedAudio("file:///tmp/bad", setOf("file:///tmp/bad"), true))
    }

    @Test fun preflightPrefersAnExistingGrantAndTakesAtMostOneNewPermissionPerAliasGroup() {
        val rows = listOf(song(store), song(document), song(other))
        val aliases = mapOf(other to store)
        val asked = mutableListOf<String>()
        val retained = selectAudioGrants(rows, aliases, setOf(other), true) {
            fail("Already accessible group requested a new grant")
            false
        }
        assertEquals(AudioSelection(listOf(song(other))), retained)
        val next = selectAudioGrants(rows, aliases, emptySet(), true) {
            asked += it
            it != store
        }
        assertEquals(listOf(store, document), asked)
        assertEquals(AudioSelection(listOf(song(document))), next)
        val fallback = selectAudioGrants(rows, aliases, emptySet(), true) { false }
        assertEquals(AudioSelection(listOf(song(store))), fallback)
        val denied = selectAudioGrants(rows, aliases, emptySet(), false) { false }
        assertEquals(AudioSelection(emptyList(), denied = 1), denied)
    }

    @Test fun inconsistentGroupsNeverTakePermissionAndCannotBlockOtherFileImports() {
        val asked = mutableListOf<String>()
        val selections = listOf(song(store), song(document).copy(title = "另一个文件"), song(other))
        val update = selectAudioGrants(selections, emptyMap(), emptySet(), false) {
            asked.add(it)
            true
        }
        assertEquals(listOf(other), asked)
        assertEquals(AudioSelection(listOf(song(other)), conflicts = 1), update)
    }
}
