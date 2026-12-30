package cn.flc.bk

import cn.flc.bk.player.PlayQueue
import cn.flc.bk.player.QueueSnapshot
import cn.flc.bk.player.Track
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.ArtistCredit
import uniffi.bk_core.Track as ApiTrack

class SongMetadataTest {
    private val people = listOf(SongArtist("A & B / C", "7"), SongArtist("同名", "1"), SongArtist("同名", "2"))
    private val track = Track("kg:sample", "场次", artist = "甲、乙", artists = people, vip = true)

    @Test fun directCreditsKeepBandLabelsAndDistinctPeopleWithTheSameName() {
        val combined = listOf(
            SongArtist("A & B / C"), SongArtist("A & B / C", "7"), SongArtist("同名", "1"),
            SongArtist("别名", "7"), SongArtist("同名", "2"), SongArtist("同名"), SongArtist("未知歌手")
        )
        assertEquals(people, track.copy(artists = combined).performers())
        assertEquals(listOf(SongArtist("甲"), SongArtist("乙")), track.copy(artists = emptyList()).performers())
        assertEquals(listOf(SongArtist("A/B")), creditedArtists(listOf(SongArtist("A/B", "0"))))
    }

    @Test fun uniffiMappingPreservesStructuredIdentityAndPrivilegeSeparately() {
        val api = ApiTrack("f".repeat(32), "18", "11", "示例", "A & B / C、同名", "示例集", "", 4000, 1,
            artistCredits = people.map { ArtistCredit(it.name, it.id) }, vip = true)
        val song = api.toSong()
        assertEquals(people, song.artists)
        assertEquals(api, song.toApi())
        assertTrue(song.vipBadge)
        assertEquals(1, song.privilege)
    }

    @Test fun queueKeepsOptionalCreditsAndIgnoresMissingOrUnusableFields() {
        val snapshot = QueueSnapshot(PlayQueue(listOf(track), 0), positionMs = 1500)
        assertEquals(snapshot, QueueSnapshot.decode(snapshot.encode()))
        val json = JSONObject(snapshot.encode())
        val row = json.getJSONArray("tracks").getJSONObject(0)
        row.remove("artists")
        row.remove("vip")
        val legacy = QueueSnapshot.decode(json.toString())
        assertEquals(1500L, legacy.positionMs)
        assertEquals(track.copy(artists = emptyList(), vip = false), legacy.order.current)
        row.put("artists", JSONArray().put(true).put(JSONArray().put("甲").put("123x")))
        assertEquals(listOf(SongArtist("甲")), QueueSnapshot.decode(json.toString()).order.current?.artists)
    }

    @Test fun storageRoundsTripsControlCharactersWithoutInterpretingObjectKeys() {
        val storage = ArtistStorage()
        val rows = listOf(SongArtist("X | Y, Z \"#\"", "1"), SongArtist("😀", "3"))
        assertEquals(rows, storage.decode(storage.encode(rows)))
        assertTrue(storage.decode("not-json").isEmpty())
        assertTrue(storage.decode("[{\"name\":\"甲\",\"user_id\":4}]").isEmpty())
    }

    @Test fun neverTreatAFileOrAnUnknownCodeAsAMembershipBadge() {
        listOf(8, 10).forEach { assertTrue(track.copy(privilege = it, vip = false).vipBadge) }
        listOf(0, 1, 6, 999).forEach { assertFalse(track.copy(privilege = it, vip = false).vipBadge) }
        assertFalse(track.copy(id = "cloud:test").vipBadge)
        assertFalse(track.copy(uri = "content://example/1").vipBadge)
    }

    @Test fun sharingDoesNotIncludeAnyPrivateFieldOrAUrlDisguisedAsMetadata() {
        val local = track.copy(id = "local:1", uri = "content://example/1", hash = "a".repeat(32))
        assertEquals("场次 — 甲、乙", local.shareText())
        assertNull(local.copy(title = "/storage/private/a.wav").shareText())
        assertNull(track.copy(id = "cloud:1").shareText())
        assertEquals("场次", track.copy(artist = "https://example.invalid/private").shareText())
        assertNull(track.copy(title = "demo token=example").shareText())
        for (path in listOf("录音(/storage/emulated/0/Private/demo.wav)", "歌手【D:\\Private\\a.wav】",
            "标题=/private/sample", "录音/storage/music/demo", "file:/data/private/audio.wav")) {
            assertNull(local.copy(title = path).shareText())
            assertEquals("场次", local.copy(artist = path).shareText())
        }
        assertEquals("A/B — A/B", local.copy(title = "A/B", artist = "A/B").shareText())
    }
}
