package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LocalMusicIndexTest {
    private val hash = "ab".repeat(16)
    private val song = Track("kg:$hash:55:70", "测试", hash = hash, audioId = "55", albumId = "70", durationMs = 90_000)
    private val file = "content://media/external/audio/media/5"
    private val local = Track("local:$file", "不同的文件名", uri = file, durationMs = 89_000)
    private val second = local.copy(id = "local:${file}2", uri = "${file}2")
    private val entry = LocalIndexEntry("guest", local.id, hash, "1".repeat(64), 41)
    private val duplicate = entry.copy(localId = second.id)
    private val sample = LocalFingerprint(hash, entry.digest, entry.bytes)

    @Test fun onlyCanonicalCatalogueOccurrencesAreEligible() {
        val index = LocalCandidates(listOf(entry, duplicate))
        assertEquals(2, index.files)
        assertEquals(1, index.recordings)
        assertTrue(song in index)
        assertTrue(song.copy(hash = hash.uppercase(), fileId = "13").asPlaylistRow() in index)
        assertTrue(listOf(
            song.copy(hash = "0".repeat(32), id = "kg:${"0".repeat(32)}:55:70"),
            song.copy(id = "kg:$hash:55:70:entry:4", fileId = "5"),
            song.copy(id = "kg:$hash:55:70:entry:4:extra", fileId = "4"),
            song.copy(id = "cloud:$hash"), song.copy(id = "restricted:55:70"),
            song.copy(audioId = "54"), song.copy(albumId = "69"), song.copy(uri = file),
            song.copy(cloudAudioId = "1"), song.copy(cloudName = "file"), song.copy(hash = null), local
        ).none { it in index })
    }

    @Test fun conflictNeverPicksByTitleOrOpensFiles() = runBlocking {
        for (other in listOf(duplicate.copy(digest = "7".repeat(64)), duplicate.copy(bytes = 42))) {
            val rows = listOf(entry, other)
            assertFalse(song in LocalCandidates(rows))
            assertNull(verifiedLocalTrack("guest", song, { rows }, { error("lookup") }, { error("read") }) { true })
        }
        assertNull(verifiedLocalTrack("guest", song, { listOf(entry.copy(owner = "other")) },
            { error("lookup") }, { error("read") }) { true })
    }

    @Test fun revokedFirstCopyAndOneSecondRoundingAreTolerated() = runBlocking {
        val reads = arrayListOf<String>()
        val resolved = verifiedLocalTrack("guest", song, { listOf(entry, duplicate) },
            { id -> if (id == local.id) local else second },
            { reads += it.id; if (it == second) sample else null }) { true }
        assertEquals(second, resolved)
        assertEquals(listOf(local.id, second.id), reads)
    }

    @Test fun replacingTheFileLinkOrTableDuringAReadInvalidatesTheResult() = runBlocking {
        for (value in listOf(sample.copy(bytes = 40), sample.copy(digest = "6".repeat(64)),
            sample.copy(hash = "9".repeat(32)))) {
            assertNull(verifiedLocalTrack("guest", song, { listOf(entry) }, { local }, { value }) { true })
        }
        assertNull(verifiedLocalTrack("guest", song, { listOf(entry) },
            { local.copy(durationMs = 88_999) }, { error("read") }) { true })
        var changed = false
        assertNull(verifiedLocalTrack("guest", song, { listOf(entry) },
            { if (changed) local.copy(uri = second.uri) else local }, { changed = true; sample }) { true })
        var cleared = false
        assertNull(verifiedLocalTrack("guest", song, { if (cleared) emptyList() else listOf(entry) },
            { local }, { cleared = true; sample }) { true })
    }

    @Test fun scanSkipsRemoteAndUnreadableRowsAndNeverReportsThemAsIndexed() = runBlocking {
        val values = mutableListOf<LocalIndexProgress>()
        val result = scanLocalIndex("guest", listOf(song, local, second),
            { check(it != song); if (it == local) sample else null }, values::add) { true }
        assertEquals(listOf(entry), result)
        assertEquals((0..3).map { LocalIndexProgress(it, 3) }, values)
    }

    @Test fun losingASessionCancelsEvenAtTheLastRead() = runBlocking {
        var active = true
        try {
            scanLocalIndex("guest", listOf(local), { active = false; sample }, {}) { active }
            fail("stale index")
        } catch (_: CancellationException) {
            assertFalse(active)
        }
        active = true
        try {
            verifiedLocalTrack("guest", song, { listOf(entry) }, { local }, { active = false; sample }) { active }
            fail("stale playback")
        } catch (_: CancellationException) {
            assertFalse(active)
        }
    }
}
