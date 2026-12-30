package cn.flc.bk

import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.CollectionInfo

class CatalogDetailsTest {
    @Test fun reopeningOnlyRecallsTheSameResourceOfThisAccountAndWindow() {
        val visits = SongBookmarks("guest")
        val public = SongBookmark("北城", true, 37, 9, "song:entry:21")
        val personal = SongBookmark("小路")
        val album = SongBookmark(index = 0, offset = 35)
        visits.save("guest", Kind.PLAYLIST, "31", public)
        visits.save("guest", Kind.USER, "31", personal)
        visits.save("guest", Kind.ALBUM, "31", album)
        visits.save("other", Kind.PLAYLIST, "31", personal)
        assertNull(visits.read("other", Kind.PLAYLIST, "31"))
        assertNull(SongBookmarks("guest").read("guest", Kind.PLAYLIST, "31"))
        assertNull(visits.read("guest", Kind.PLAYLIST, "32"))
        assertEquals(personal, visits.read("guest", Kind.USER, "31"))
        visits.dropUserPlaylist("31")
        assertNull(visits.read("guest", Kind.USER, "31"))
        assertEquals(public, visits.read("guest", Kind.PLAYLIST, "31"))
        assertEquals(album, visits.read("guest", Kind.ALBUM, "31"))
        visits.clear()
        assertNull(visits.read("guest", Kind.PLAYLIST, "31"))
        assertNull(visits.read("guest", Kind.ALBUM, "31"))
    }

    @Test fun onlyBoundedValidBookmarksSurviveAndReadingPromotesAnEntry() {
        val visits = SongBookmarks("guest")
        val value = SongBookmark("保留")
        for ((kind, id) in listOf(Kind.USER to "0", Kind.PLAYLIST to "?", Kind.ALBUM to "03",
            Kind.DAILY to "3", Kind.FM to "3", Kind.CLOUD to "3", Kind.ARTIST to "3")) {
            visits.save("guest", kind, id, value)
            assertNull(visits.read("guest", kind, id))
        }
        fun read(id: Int) = visits.read("guest", Kind.ALBUM, id.toString())
        fun save(id: Int, bookmark: SongBookmark) = visits.save("guest", Kind.ALBUM, id.toString(), bookmark)
        for (i in 1..12) save(i, value)
        assertEquals(value, read(1))
        save(13, value)
        assertEquals(value, read(1))
        assertNull(read(2))
        save(3, SongBookmark())
        save(4, SongBookmark("大".repeat(513)))
        save(5, SongBookmark(anchor = "a".repeat(513)))
        for (i in 3..5) assertNull(read(i))
        assertEquals(value, read(13))
    }

    @Test fun nestedLinksCollapseCyclesAndTopLevelNavigationClearsTheTrail() {
        data class Page(val key: String, val offset: Int)
        val path = DetailTrail<Page> { it.key }
        val artist = Page("artist", 17)
        path.open(artist, false)
        path.open(Page("album", 0), true)
        path.open(Page("artist", 0), true)
        assertSame(artist, path.current)
        path.back()
        assertNull(path.current)
        path.open(artist, false)
        path.open(Page("album", 12), true)
        path.back()
        assertSame(artist, path.current)
        path.open(Page("album", 12), true)
        path.open(Page("rank", 0), false)
        path.back()
        assertNull(path.current)
        path.open(artist, false)
        path.reset()
        assertNull(path.current)
    }

    @Test fun separateCollaboratorsWithoutSplittingSingleNamesOnInternalSlash() {
        assertEquals(listOf("甲", "乙", "丙", "丁"), artistCredits("甲、乙 ＆ 丙 / 丁,  甲"))
        assertEquals(listOf("One", "Two", "Three"), artistCredits("One feat. Two Ft. Three"))
        assertEquals(listOf("A/B"), artistCredits(" A/B "))
        assertEquals(listOf("Band"), artistCredits("Band"))
        assertTrue(artistCredits("   ").isEmpty())
    }

    @Test fun linkedParentsCanBeUpdatedOrInvalidatedAfterServerReadback() {
        data class Page(val key: String, var revision: Int = 1)
        val path = DetailTrail<Page> { it.key }
        path.open(Page("favorite"), false)
        path.open(Page("playlist"), true)
        path.open(Page("artist"), true)
        path.forEachParent { if (it.key == "favorite") it.revision++ }
        path.dropParentsIf { it.key == "playlist" }
        path.back()
        assertEquals(Page("favorite", 2), path.current)
        path.back()
        assertNull(path.current)
    }

    @Test fun artistResolverKeepsOnlyExactNamesAndNeverPicksAnAmbiguousHit() {
        val cards = listOf(
            CollectionInfo("0", "作者", ""), CollectionInfo("5", "作者甲", ""),
            CollectionInfo("1", "作者", ""), CollectionInfo("1", "作者", ""),
            CollectionInfo("2", "作者", ""), CollectionInfo("3", "Ａ  Name", "")
        )
        assertEquals(listOf("1", "2"), matchingArtists(" 作者 ", cards).map { it.id })
        assertEquals("3", matchingArtists("a name", cards).single().id)
        assertTrue(matchingArtists("作", cards).isEmpty())
        assertTrue(matchingArtists("", cards).isEmpty())
    }
}
