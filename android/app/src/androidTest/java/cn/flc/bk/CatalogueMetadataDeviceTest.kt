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

/** Explicit guest-only public metadata and image smoke test. Never request a song or lyric. */
@RunWith(AndroidJUnit4::class)
class CatalogueMetadataDeviceTest {
    @Test fun guestReadsTagsAndReconstructsCoverlessRowsWithoutChangingPlaylistIdentity() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")
        val session = withTimeout(5000) { Catalog.active.filterNotNull().first() }
        assumeTrue(session.login == null)
        val raw = Catalog.guest.rank("8888", 1, 20)
        val songs = raw.tracks.filterNot { it.unavailable }.map { it.toSong().copy(artwork = "") }
            .filter { it.catalogueRequest() != null && safeId(it.audioId) }.take(12)
        assertTrue("No catalogue IDs on public chart", songs.isNotEmpty())
        val ids = songs.map { it.audioId }
        val genres = Catalog.shuffleGenres(ids + ids + listOf("", "-1"))
        assertTrue("No published tags in public chart sample", genres.isNotEmpty())
        assertTrue(genres.keys.all { it in ids })
        assertTrue(genres.values.all { names ->
            names.size in 1..8 && names.distinct() == names && names.all { it.length in 1..128 }
        })

        val covers = songs.map { song -> async { session.covers.resolve(song) } }.awaitAll()
        val hit = covers.indexOfFirst { it != null }
        assertTrue("No matching public cover", hit >= 0)
        assertTrue(covers.filterNotNull().all { it.startsWith("https://") && it == stableCover(it) })
        val selected = songs[hit]
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var pixels = 0
        ArtworkCache.display(context, session, selected, background = false) { bytes ->
            val bitmap = requireNotNull(bytes.decodeCover(160))
            try { pixels = maxOf(bitmap.width, bitmap.height) } finally { bitmap.recycle() }
        }
        android.util.Log.i("BKTest", "catalogue rows=${songs.size} tagged=${genres.size} " +
            "matched=${covers.count { it != null }} thumbnail=$pixels")
        assertTrue("No usable cover pixels", pixels in 1..160)
        assertEquals("", selected.artwork)
        assertEquals(selected.recordingId, selected.catalogueRequest()?.id)
    }
}
