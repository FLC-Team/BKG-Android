package cn.flc.bk

import cn.flc.bk.player.PlayQueue
import cn.flc.bk.player.QueueSnapshot
import cn.flc.bk.player.Track
import org.json.JSONObject
import uniffi.bk_core.Track as ApiTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongSharingTest {
    private val song = Track(
        "kg:example:23:45:entry:6", "歌曲 (Live)", artist = "甲", album = "现场",
        hash = "a".repeat(32), audioId = "23", albumId = "45", fileId = "6",
        artwork = "https://example.invalid/private.jpg",
        artists = listOf(SongArtist("甲", "7"), SongArtist("乙", "8"), SongArtist("别名", "7"))
    )

    private val page = "https://www.kugou.com/song/example.html"
    private val publicSong = ApiTrack("a".repeat(32), "45", "23", "样本", "甲", "合辑", "", 1000L,
        1, fileId = "6", officialPage = page)

    @Test fun publicSongPageKeepsCreditsAndEntryButDoesNotEnterOutgoingMetadata() {
        val row = publicSong.publicRow("g_1")
        assertEquals("样本 — 甲\n专辑：合辑\n$page", row.shareText())
        assertEquals("", row.toApi().officialPage)
        assertEquals("", row.catalogueRequest()?.officialPage)
        assertEquals(page, publicSong.toSong().officialPage)
        val alternate = "https://www.kugou.com/mixsong/ABcd1234.html"
        assertEquals(alternate, publicSong.copy(officialPage = alternate).toSong().shareText()?.lines()?.last())
        val snapshot = QueueSnapshot(PlayQueue(listOf(row), 0))
        assertEquals(row, QueueSnapshot.decode(snapshot.encode()).order.current)
        val old = JSONObject(snapshot.encode())
        old.getJSONArray("tracks").getJSONObject(0).remove("officialPage")
        assertEquals("", QueueSnapshot.decode(old.toString()).order.current?.officialPage)
    }

    @Test fun badLinksNeverReachShareOrQueueEvenWhenSuppliedByStorage() {
        val row = publicSong.publicRow("g_1")
        for (bad in listOf(
            "$page#private", "$page?auth=test", "$page\n", "http://www.kugou.com/song/a.html",
            "https://www.kugou.com/song/123456789012.html", "https://www.kugou.com/song/../share.html",
            "https://www.kugou.com.evil.invalid/song/a.html", "https://www.kugou.com/song/a%2Fdownload.html",
            "https://www.kugou.com/song/a.mp3", "https://audio.kugou.com/song/foo.html",
            "https://user@www.kugou.com/song/foo.html", "https://www.kugou.com/song/${"f".repeat(32)}.html"
        )) {
            val forged = row.copy(officialPage = bad)
            assertEquals("", publicSong.copy(officialPage = bad).toSong().officialPage)
            assertEquals("样本 — 甲\n专辑：合辑", forged.shareText())
            val snapshot = JSONObject(QueueSnapshot(PlayQueue(listOf(forged), 0)).encode())
            val item = snapshot.getJSONArray("tracks").getJSONObject(0)
            assertFalse(item.has("officialPage"))
            item.put("officialPage", bad)
            assertEquals("", QueueSnapshot.decode(snapshot.toString()).order.current?.officialPage)
        }
        assertEquals("", row.copy(audioId = "22").publicSongPage())
        assertEquals("", row.copy(hash = "b".repeat(32)).publicSongPage())
        assertEquals("", row.copy(id = "cloud:1", cloudAudioId = "2").publicSongPage())
        val local = Track("local:content://provider/item", "样本", uri = "content://provider/item", officialPage = page)
        assertEquals("样本", local.shareText())
    }

    @Test fun bothEntryPointsUseOnlyTheDisplayTitleNamesAndAlbum() {
        val expected = "歌曲 (Live) — 甲、乙\n专辑：现场"
        assertEquals(expected, song.shareText())
        assertEquals(expected, song.copy(artist = "").shareText())
        assertEquals(expected, song.copy(artist = "甲、乙").shareText())
        assertEquals("歌曲 (Live) — 组合\n专辑：现场", song.copy(artist = "组合").shareText())
        assertEquals("歌曲 (Live) — 甲、乙", song.copy(album = "   ").shareText())
        assertEquals("歌曲 (Live)", song.copy(artist = "", artists = emptyList(), album = "").shareText())
        assertEquals("歌曲 (Live) — 甲\n专辑：现场", song.copy(artist = "", artists = listOf(
            SongArtist("甲", "7"), SongArtist("https://example.invalid/private", "8")
        )).shareText())
    }

    @Test fun metadataCannotIntroduceLinksPathsMediaOrPrivateValues() {
        for (unsafe in listOf(
            "https://www.kugou.com/song/example.html",
            "https://audio.kugou.com/private.mp3?token=sample",
            "https://www.kugou.com.evil.invalid/share", "www.kugou.com",
            "ｈｔｔｐｓ：／／example.invalid", "https%3A%2F%2Fexample.invalid",
            "javascript:alert(1)", "content://provider/private", "file:/data/private",
            "/storage/emulated/0/file", "disk/private", "../demo", "C:\\private\\demo",
            "唱片 ∕ private", "private.m4a", "private.flac",
            "标题\n伪造下一行", "甲\u2028乙", "甲\u202e乙", "甲\u200b乙",
            "name@example.invalid", "uid: 123", "签名?key=test", "cookie=sample",
            "Bearer sample", "dfid：sample", "user_id 123", "token%3Dsample",
            "a".repeat(32), "12345678901", "曲".repeat(513)
        )) {
            assertNull(song.copy(title = unsafe).shareText())
            assertEquals("歌曲 (Live)\n专辑：现场", song.copy(artist = unsafe).shareText())
            assertEquals("歌曲 (Live) — 甲、乙", song.copy(album = unsafe).shareText())
        }
    }

    @Test fun titleLookupDoesNotNeedAShareableAlbumOrExternalText() {
        val compound = song.copy(title = "Day/Night", album = "www.example.invalid")
        assertTrue(compound.canFindTitle())
        assertNull(compound.shareText())
        assertFalse(compound.copy(id = "local:1", uri = "content://provider/file").canFindTitle())
        assertFalse(compound.copy(id = "cloud:1").canFindTitle())
        assertFalse(compound.copy(title = "file:///private").canFindTitle())
    }

    @Test fun localLabelsRemainTextOnlyAndPrivateOrMixedSourcesStayHidden() {
        val local = Track("local:content://provider/sample", "A/B", artist = "AC/DC",
            album = "精选集", uri = "content://provider/sample")
        assertEquals("A/B — AC/DC\n专辑：精选集", local.shareText())
        assertNull(local.copy(uri = "https://example.invalid/private").shareText())
        assertNull(song.copy(uri = local.uri).shareText())
        assertNull(song.copy(id = "cloud:example").shareText())
        assertNull(song.copy(id = "restricted:1:2").shareText())
        assertNull(song.copy(id = "unknown:private").shareText())
        assertNull(song.copy(cloudAudioId = "7").shareText())
        assertNull(song.copy(cloudName = "private").shareText())
    }
}
