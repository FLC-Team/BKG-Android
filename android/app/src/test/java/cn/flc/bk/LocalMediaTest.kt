package cn.flc.bk

import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class LocalMediaTest {
    private val folder = "primary:Music/Demo"
    private val filename = "Example.01 (live).mp3"

    @Test fun matchesOnlyDirectLyricsInTheExactDirectoryAndVolume() {
        val location = checkNotNull(LocalLyricLocation.document("$folder/$filename"))
        val lyric = "Example.01 (live).LRC"
        assertTrue(location.matches("$folder/$lyric", lyric))
        assertFalse(location.matches("primary:Music/Other/$lyric", lyric))
        assertFalse(location.matches("1234-abcd:Music/Demo/$lyric", lyric))
        assertFalse(location.matches("$folder/Sub/$lyric", lyric))
        assertFalse(location.matches("$folder/$lyric", "other.lrc"))
        assertFalse(location.matches("$folder/Example.01 (live).lrc.bak", "Example.01 (live).lrc.bak"))
        assertFalse(location.matches("$folder/example.01 (live).lrc", "example.01 (live).lrc"))
        assertFalse(location.matches("$folder/Example.01.lrc", "Example.01.lrc"))
    }

    @Test fun mappedMediaNeedsAnUnambiguousGrantedParent() {
        val folders = listOf("primary:Music/Demo", "ABCD-1234:Music/Demo")
        fun locate(volume: String, path: String, name: String = filename) =
            LocalLyricLocation.media(volume, path, name, folders)
        assertEquals(LocalLyricLocation.document("$folder/$filename"), locate("external_primary", "Music/Demo/"))
        assertEquals("ABCD-1234:Music/Demo", locate("abcd-1234", "Music/Demo")?.folder)
        assertNull(locate("external_primary", "Music/demo"))
        assertNull(locate("external_primary", "Music/Demo/Nested/"))
        assertNull(locate("external_primary", "Music/Demo", "../$filename"))
        assertNull(locate("external", "Music/Demo"))
        assertNull(LocalLyricLocation.media("external_primary", "Music/Demo", filename, emptyList()))
        assertNull(LocalLyricLocation.media("external_primary", "Music/Demo", filename, folders + "PRIMARY:Music/Demo"))
    }

    @Test fun rejectsRootTraversalAndOpaqueDocumentIds() {
        for (id in listOf("", "primary:", "primary:/Music", "primary:Music/", "audio:1/..", "primary:.", "primary:Music//Demo",
            "primary:Music/../Demo", "primary:Music\\Other", "primary:Music:Other", "primary:Music\u0000")) {
            assertFalse(id, validLyricFolder(id))
        }
        assertNull(LocalLyricLocation.document("audio:1"))
        assertNull(LocalLyricLocation.document("primary:Music/.mp3"))
        assertNull(LocalLyricLocation.document("primary:Music/untitled"))
        assertNull(LocalLyricLocation.document("primary:Music/untitled."))
        assertNotEquals(localFolderKey("guest"), localFolderKey("account-a"))
        assertNotEquals(localFolderKey("account-a"), localFolderKey("account-b"))
    }

    @Test fun artworkUsesAudioIdentityEvenWhenAlbumArtworkIsPresent() {
        val art = "content://media/external/audio/albumart/3"
        val track = Track("a", "Demo", artwork = art, uri = "content://media/external/audio/media/20")
        val second = track.copy(id = "b", uri = "content://media/external/audio/media/21")
        assertEquals(track.uri, track.coverKey())
        assertNotEquals(track.coverKey(), second.coverKey())
        assertEquals(art, track.copy(uri = null).coverKey())
        assertNull(track.copy(uri = null, artwork = "").coverKey())
    }

    @Test fun boundedDecodePreservesAspectAndDoesNotUpscale() {
        assertEquals(CoverSize(4, 1024, 512), coverSize(8064, 4032, 1024))
        assertEquals(CoverSize(8, 160, 320), coverSize(2000, 4000, 320))
        assertEquals(CoverSize(1, 90, 60), coverSize(90, 60, 160))
        assertEquals(1, coverSize(1, 8000, 160).width)
        assertThrows(IllegalArgumentException::class.java) { coverSize(0, 50, 320) }
        assertThrows(IllegalArgumentException::class.java) { coverSize(8500, 8500, 320) }
        assertThrows(IllegalArgumentException::class.java) { coverSize(50, 50, 0) }
    }
}
