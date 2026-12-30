package cn.flc.bk

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException
import uniffi.bk_core.BkClient
import uniffi.bk_core.CollectionPage

/** Opt in on a disposable guest emulator. Only the four public search metadata methods
 * are called. Bypass search history, suggestions, image rendering and playback entirely.
 */
@RunWith(AndroidJUnit4::class)
class SearchPagingDeviceTest {
    @Test fun songs() = pages(Kind.SONG) { page ->
        val rows = search("雨声", page, SEARCH_SIZE)
        assertTrue(rows.searchCaptions.isEmpty())
        Results(tracks = rows.tracks.map { it.toSong() }, total = rows.total, page = page, estimated = rows.estimated)
    }

    @Test fun albums() = pages(Kind.ALBUM) { page -> searchAlbums("钢琴", page, SEARCH_SIZE).cards(page) }

    @Test fun artists() = pages(Kind.ARTIST) { page -> searchArtists("王", page, SEARCH_SIZE).cards(page) }

    @Test fun publicPlaylists() = pages(Kind.PLAYLIST) { page ->
        searchPlaylists("轻音乐", page, SEARCH_SIZE).cards(page)
    }

    private fun CollectionPage.cards(page: Int) = Results(cards = items, total = total, page = page,
        estimated = estimated, received = rawCount, searchCaptions = searchCaptions)

    /** Raw rows advance the cursor. Captions and ordered identities belong to retained
     * occurrences, including repeated recordings or cards that happen to overlap pages.
     */
    private fun pages(kind: Kind, read: suspend BkClient.(Int) -> Results) = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" && "x86_64" in Build.SUPPORTED_ABIS)
        val session = withTimeout(5000) { Catalog.active.filterNotNull().first() }
        assumeTrue(session.login == null && session.owner == "guest" && session.isCurrentSession())
        assertEquals(50, SEARCH_SIZE)
        var window = SearchWindow()
        var confirmed: Int? = null
        val seen = mutableListOf<List<String>>()
        val labels = mutableListOf<String>()
        for (page in 1..2) {
            assumeTrue(session.isCurrentSession())
            val batch = try {
                Catalog.guest.read(page)
            } catch (error: ApiException) {
                // The test runner prints assertion messages. Never include the original response.
                throw AssertionError("${kind.name} page $page: ${error.javaClass.simpleName}")
            }
            assumeTrue(session.isCurrentSession())
            val tag = "${kind.name} page=$page"
            Log.i("BKTest", "$tag raw=${batch.received} visible=${batch.count} total=${batch.total} " +
                "captions=${batch.searchCaptions.count { it.isNotEmpty() }} estimated=${if (batch.estimated) 1 else 0}")
            assertTrue("$tag raw size", batch.received in 1..SEARCH_SIZE)
            assertTrue("$tag retained size", batch.count in 1..batch.received)
            val ids = if (kind == Kind.SONG) {
                assertTrue("$tag invalid recording", batch.tracks.all {
                    it.title.isNotBlank() && it.durationMs >= 0 && it.catalogueRequest() != null
                })
                batch.tracks.map { it.id }
            } else {
                assertTrue("$tag invalid card", batch.cards.all {
                    it.title.isNotBlank() && (if (kind == Kind.PLAYLIST) publicPlaylistId(it.id) else safeId(it.id))
                })
                assertEquals("$tag captions", batch.count, batch.searchCaptions.size)
                assertTrue("$tag unsafe caption", batch.searchCaptions.all { value ->
                    value.codePointCount(0, value.length) <= 97 && "://" !in value &&
                        value.none { it.isISOControl() || it in "<>\\" }
                })
                labels += batch.searchCaptions.map { it.publicMediaLabel().orEmpty() }
                batch.cards.map { it.id }
            }
            assertTrue("$tag repeated ordered page", ids !in seen)
            seen.add(ids)
            val received = window.data.received + batch.received
            val probe = if (batch.received == SEARCH_SIZE) 1 else 0
            if (batch.estimated) {
                assertEquals("$tag inferred total", (page - 1) * SEARCH_SIZE + batch.received + probe, batch.total)
            } else {
                assertTrue("$tag total below received count", batch.total >= received)
                confirmed = batch.total
            }
            window = window.append(kind, batch)
            val merged = window.data
            assertEquals("$tag raw cursor", received, merged.received)
            assertEquals("$tag total", confirmed ?: (received + probe), merged.total)
            assertTrue("$tag caption order", labels == merged.searchCaptions)
            val ordered = if (kind == Kind.SONG) merged.tracks.map { it.id } else merged.cards.map { it.id }
            assertTrue("$tag retained order", ordered == seen.flatten())
            if (page == 1) assertTrue("$tag cannot reach page 2", merged.more)
            val repeated = runCatching { window.append(kind, batch.copy(page = page + 1)) }
            assertTrue("$tag accepted repeated page", repeated.exceptionOrNull() is IllegalStateException)
        }
        if (kind != Kind.SONG) {
            assertTrue("${kind.name} lost all captions across both public pages", labels.any { it.isNotBlank() })
        }
    }
}
