package cn.flc.bk

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CatalogDetail
import uniffi.bk_core.CollectionInfo

@RunWith(AndroidJUnit4::class)
class CatalogPagesTest {
    private fun record(id: String, title: String) = CatalogDetail(
        id, title, "", "", "", "", "", "", -1, emptyList()
    )

    @Test fun staleHeadersAndOldSortResultsCannotReplaceTheCurrentPage() = runBlocking {
        withTimeout(5000) { Catalog.active.filterNotNull().first() }
        val page = CatalogPage(Sheet(Kind.ARTIST, CollectionInfo("7", "测试", "")))
        page.describe(this) {
            try { awaitCancellation() } catch (_: CancellationException) { record("7", "old") }
        }
        yield()
        page.describe(this) { record("7", "new") }
        yield()
        assertEquals("new", page.info?.title)
        page.describe(this) { record("8", "wrong") }
        yield()
        assertEquals("new", page.info?.title)
        assertNotNull(page.infoError)
        page.listAlbums(this, false, false) {
            try { awaitCancellation() } catch (_: CancellationException) {
                Results(cards = listOf(CollectionInfo("1", "old", "")), total = 1, page = 1)
            }
        }
        yield()
        page.listAlbums(this, false, true) {
            Results(cards = listOf(CollectionInfo("2", "hot", "")), total = 2, page = it)
        }
        yield()
        page.listAlbums(this, true, true) { error("临时错误") }
        yield()
        assertEquals("hot", page.albums.cards.single().title)
        assertNotNull(page.albums.error)
        assertTrue(page.nextAppend)
        page.listAlbums(this, false, true) { error("刷新失败") }
        yield()
        assertFalse(page.nextAppend)
        assertEquals("hot", page.albums.cards.single().title)
        page.listAlbums(this, true, true) {
            Results(cards = listOf(CollectionInfo("3", "next", "")), total = 2, page = it)
        }
        yield()
        assertEquals(listOf("2", "3"), page.albums.cards.map { it.id })
        page.leave()
        assertFalse(page.fetching || page.albums.loading)
    }

    /** Explicit opt-in. Only public record metadata is examined, no media URL is opened. */
    @Test fun publicArtistAndAlbumMetadata() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")
        val client = Catalog.guest
        val name = "周杰伦"
        val artist = matchingArtists(name, client.searchArtists(name, 1, 10).items).first()
        val detail = client.artistDetail(artist.id)
        assertEquals(artist.id, detail.id)
        assertTrue(detail.title.isNotBlank())
        val latest = client.artistAlbums(artist.id, 1, 30, false)
        assertTrue(latest.items.isNotEmpty())
        val hot = client.artistAlbums(artist.id, 1, 30, true)
        assertTrue(hot.items.isNotEmpty())
        val album = client.albumDetail(hot.items.first().id)
        assertEquals(hot.items.first().id, album.id)
        assertTrue(album.title.isNotBlank())
        val songs = client.album(album.id, 1, 50)
        assertTrue(songs.tracks.isNotEmpty())
        assertTrue(songs.total >= songs.tracks.size)
        val hash = Regex("[a-fA-F0-9]{32}")
        // Compilations can preserve a track's original release instead of the collection ID.
        assertTrue(songs.tracks.all {
            !it.unavailable && safeId(it.albumId) && (safeId(it.albumAudioId) || hash.matches(it.hash))
        })
        android.util.Log.i("BKTest", "artist=true albums=${latest.items.size}/${hot.items.size} " +
            "authors=${album.artists.size} tracks=${songs.tracks.size}")
    }

    @Test fun publicRankHeader() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")
        val client = Catalog.guest
        val rank = client.ranks().first()
        val latest = client.rankInfo(rank.id, "")
        assertEquals(rank.id, latest.id)
        assertTrue(latest.title.isNotBlank())
        val current = client.rank(rank.id, 1, 50)
        assertTrue(current.tracks.isNotEmpty())
        val period = client.rankPeriods(rank.id).firstOrNull()
        if (period != null) {
            assertEquals(rank.id, client.rankInfo(rank.id, period.id).id)
            val historical = client.rankPeriod(rank.id, period.id, 1, 50)
            assertTrue(historical.tracks.isNotEmpty())
            assertTrue(historical.total >= historical.tracks.size)
            android.util.Log.i("BKTest", "rank rows current=${current.tracks.size} volume=${historical.tracks.size}")
        } else android.util.Log.i("BKTest", "rank rows current=${current.tracks.size} no volumes")
    }
}
