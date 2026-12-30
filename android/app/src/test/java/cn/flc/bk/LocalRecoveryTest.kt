package cn.flc.bk

import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class LocalRecoveryTest {
    private val old = "content://media/external/audio/media/73"
    private val moved = "content://com.android.externalstorage.documents/document/primary%3AMusic%2Fx.flac"
    private val media = "content://media/external/audio/media/85"
    private val document = "content://com.android.providers.media.documents/document/audio%3A85"
    private val provider = "content://org.example.audio/document/512"
    private fun song(raw: String) = Track("local:$raw", "测试曲", "演唱者", "专辑", durationMs = 67_852, uri = raw)

    @Test fun onlyPlainContentReferencesAreEligibleForAnAudioRelink() {
        for (raw in listOf(old, moved, document, provider, "content://com.example.app_1/a%20b/音频")) {
            assertTrue(raw, localContentUri(raw))
        }
        for (raw in listOf(null, "content://", "content:///x", "file:///tmp/1", "https://example.invalid",
            "content://100@media/external/audio/media/1", "content://org.example/a?token=x",
            "content://org.example/a#data", "content://org.example/a%00", "content://org.example/a%5cb",
            "content://org.example/a\nb", "content://org.example/%ZZ", "content://org.example/")) {
            assertFalse(raw, localContentUri(raw))
        }
    }

    @Test fun staleSelectionCloudAndRemoteRowsCannotBeRelinked() {
        val row = song(old)
        val next = song(moved)
        for (bad in listOf(row.copy(uri = null), row.copy(hash = "a"), row.copy(audioId = "7"),
            row.copy(cloudAudioId = "9"), row.copy(id = "kg:85"), row.copy(uri = "file:///music.wav"))) {
            assertThrows(LocalSelectionError::class.java) { validateLocalSelection(bad, next, emptyMap()) }
            assertThrows(LocalSelectionError::class.java) { validateLocalSelection(row, bad, emptyMap()) }
        }
        assertThrows(LocalSelectionError::class.java) { validateLocalTarget(emptyList(), row, next, emptyMap()) }
        assertThrows(LocalSelectionError::class.java) {
            validateLocalTarget(listOf(row.copy(uri = provider)), row, next, emptyMap())
        }
    }

    @Test fun distinctUriNeedsEvidenceAndConflictingTagsEvenVetoReusedMediaIds() {
        val row = song(old)
        val next = song(moved)
        validateLocalTarget(listOf(row), row, next.copy(durationMs = 68_000), emptyMap())
        for (bad in listOf(next.copy(title = "另一首"), next.copy(artist = "另一歌手"),
            next.copy(album = "其他版本"), next.copy(durationMs = 69_000))) {
            assertThrows(LocalSelectionError::class.java) { validateLocalSelection(row, bad, emptyMap()) }
            assertThrows(LocalSelectionError::class.java) { validateLocalSelection(row, bad, mapOf(moved to old)) }
        }
        for (bad in listOf(next.copy(title = "本地音乐"), next.copy(artist = ""), next.copy(durationMs = 0))) {
            assertThrows(LocalSelectionError::class.java) { validateLocalSelection(row, bad, emptyMap()) }
        }
        validateLocalSelection(row, next.copy(durationMs = 0), mapOf(moved to old))
    }

    @Test fun anAlreadyBoundDocumentOrItsMediaAliasCannotBeClaimedByAnotherRow() {
        val row = song(old)
        for (existing in listOf(song(moved), song(document), song(media), song(provider).copy(id = song(media).id))) {
            assertThrows(LocalSelectionError::class.java) {
                validateLocalTarget(listOf(row, existing), row, song(moved), mapOf(moved to media))
            }
        }
    }

    @Test fun repeatedImportsOfAMovedProviderFileKeepTheOriginalIdentityAndSingleRow() {
        val row = song("content://org.example.audio/document/111").copy(uri = provider)
        val result = localUpdate(listOf(row), listOf(song(provider)), emptyMap(), setOf(provider))
        assertEquals(0, result.added)
        assertTrue(result.obsolete.isEmpty())
        assertEquals(row, result.tracks.single())
    }

    @Test fun reimportingAnObsoleteOpaqueProviderPathCannotUndoAConfirmedMove() {
        val first = song("content://org.example.audio/document/111")
        val current = first.copy(uri = provider)
        val grants = setOf(provider, checkNotNull(first.uri))
        val rejected = localUpdate(listOf(current), listOf(first), emptyMap(), grants)
        assertEquals(1, rejected.conflicts)
        assertTrue(rejected.tracks.isEmpty())
        assertTrue(rejected.obsolete.isEmpty())
        val together = localUpdate(listOf(current), listOf(first, song(provider)), emptyMap(), grants)
        assertEquals(listOf(current), together.tracks)
        assertEquals(0, together.added)
    }

    @Test fun rescansKeepAMovedRecordingAndNeverReplaceItWithARecycledMediaId() {
        val row = song(old).copy(uri = moved)
        val reindexed = mapOf(moved to media)
        val scan = localUpdate(listOf(row), listOf(song(media)), reindexed, setOf(moved))
        assertEquals(row, scan.tracks.single())
        assertEquals(0, scan.added)
        val unrelated = song(old).copy(title = "旧编号对应的新文件")
        val conflict = localUpdate(listOf(row), listOf(unrelated, song(media)), reindexed, setOf(moved))
        assertEquals(row, conflict.tracks.single())
        assertTrue(conflict.obsolete.isEmpty())
        assertEquals(1, conflict.conflicts)
        assertTrue(LocalImport(conflict.tracks).message(1, 0, 1).contains("保留原记录"))
    }

    @Test fun withdrawnDocumentGrantCanFallBackToTheCurrentMediaUriWithoutLosingTheStableId() {
        val row = song(old).copy(uri = moved)
        val result = localUpdate(listOf(row), listOf(song(media)), mapOf(moved to media), emptySet())
        assertEquals(row.copy(uri = media), result.tracks.single())
        assertEquals(0, result.added)
        assertTrue(result.obsolete.isEmpty())
    }

    @Test fun sameTagsCannotConcealFileReplacementOrChangedDescriptorBoundsDuringReview() {
        val version = LocalAudioVersion(1, 30, 420, 0, 420, 15, 20, 0, 0)
        val selected = InspectedAudio(song(provider), version)
        requireSameAudio(selected, selected.copy())
        for (changed in listOf(version.copy(device = 2), version.copy(inode = 31), version.copy(offset = 1),
            version.copy(length = 128), version.copy(bytes = 500), version.copy(modifiedNanos = 1),
            version.copy(changedNanos = 1), version.copy(modified = 16), version.copy(changed = 21), null)) {
            assertThrows(LocalSelectionError::class.java) {
                requireSameAudio(selected, selected.copy(version = changed))
            }
        }
        val weak = selected.copy(version = null)
        requireSameAudio(weak, weak.copy())
        assertThrows(LocalSelectionError::class.java) {
            requireSameAudio(weak, weak.copy(song = selected.song.copy(artist = "另一位")))
        }
    }
}
