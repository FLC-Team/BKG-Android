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
import uniffi.bk_core.ApiException
import uniffi.bk_core.CollectionInfo

@RunWith(AndroidJUnit4::class)
class PlaylistOverviewTest {
    @Test fun onlyPublicListsCanRetrieveLinksAndLateResultsAreIgnored() = runBlocking {
        withTimeout(5000) { Catalog.active.filterNotNull().first() }
        val origin = CollectionInfo("400", "原始", "")
        val other = CollectionInfo("g_2", "对照", "")
        var unexpected = 0
        for (kind in listOf(Kind.USER, Kind.ARTIST, Kind.ALBUM, Kind.CLOUD)) {
            CatalogPage(Sheet(kind, origin)).recommend(this) { unexpected++; listOf(other) }
        }
        val page = CatalogPage(Sheet(Kind.PLAYLIST, origin))
        page.recommend(this) {
            assertEquals("400", it)
            listOf(origin, other, other, other.copy(id = "0"), other.copy(id = "nan"))
        }
        yield()
        assertEquals(0, unexpected)
        assertEquals(listOf(other), page.similar)
        page.recommend(this) { error("重试") }
        yield()
        assertTrue(page.relatedError)
        assertEquals(listOf(other), page.similar)
        page.recommend(this) {
            try { awaitCancellation() }
            catch (_: CancellationException) { listOf(other.copy(id = "stale")) }
        }
        yield()
        page.leave()
        page.recommend(this) { emptyList() }
        yield()
        assertFalse(page.relatedError || page.findingSimilar)
        assertTrue(page.similar?.isEmpty() == true)
    }

    private fun online() = assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")

    /** The asynchronous binding reports every failure at runBlocking. Keep only the
     * step and the typed error in the report, without titles, IDs or request details.
     */
    private suspend fun <T> publicRead(step: String, read: suspend () -> T): T = try {
        read()
    } catch (error: ApiException) {
        throw AssertionError("$step: ${error.javaClass.simpleName}")
    }

    /** Public IDs come from the live discovery response. No account writes or audio requests. */
    @Test fun publicPlaylistWithIndependentOverviewAndSimilarGroups() = runBlocking<Unit> {
        online()
        val guest = Catalog.guest
        val lists = publicRead("playlist directory") { guest.topPlaylists("0", 1, 30) }
        assertTrue(lists.rawCount >= lists.items.size)
        val first = lists.items.first()
        val detail = publicRead("playlist details") { guest.playlistDetail(first.id) }
        assertEquals(first.id, detail.id)
        assertTrue(detail.title.isNotBlank())
        val related = publicRead("similar playlists") { guest.similarPlaylists(first.id) }
        assertTrue(related.all { publicPlaylistId(it.id) && it.id != first.id && it.title.isNotBlank() })
        assertEquals(related.size, related.distinctBy { it.id }.size)
        android.util.Log.i("BKTest", "playlist cards=" + lists.items.size + "/" + lists.rawCount +
            " intro=" + detail.intro.isNotBlank() + " similar=" + related.size)
        related.firstOrNull()?.let { child ->
            assertEquals(child.id, publicRead("similar playlist details") { guest.playlistDetail(child.id) }.id)
        }
        // Optional manual fixture. Only IDs advertised by this public response are eligible.
        val position = InstrumentationRegistry.getArguments().getString("largeListPosition")?.toInt()
        if (position != null) {
            val sample = lists.items[position - 1]
            var result = Results()
            do {
                val page = result.page + 1
                val raw = guest.playlist(sample.id, page, 50)
                result = result.plusPage(Results(raw.tracks.map { it.publicRow(sample.id) },
                    total = raw.total, page = page, estimated = raw.estimated))
            } while (result.more)
            assertTrue(result.count >= 900)
            val eligible = result.tracks.playableRows()
            assertFalse(eligible.any { it.unavailable })
            assertEquals(result.tracks.count { it.unavailable }, result.count - eligible.size)
            android.util.Log.i("BKTest", "large pages=" + result.page + " rows=" + result.count +
                " eligible=" + eligible.size + " firstRestricted=" + (result.tracks.indexOfFirst { it.unavailable } + 1))
        }
    }

    @Test fun defaultWordAndPublicTags() = runBlocking<Unit> {
        online()
        val word = Catalog.guest.searchDefault()
        val tags = Catalog.guest.playlistTags()
        assertTrue(tags.any { safeId(it.id) && it.title.isNotBlank() })
        android.util.Log.i("BKTest", "default available=" + word.isNotBlank() + " tags=" + tags.size)
    }
}
