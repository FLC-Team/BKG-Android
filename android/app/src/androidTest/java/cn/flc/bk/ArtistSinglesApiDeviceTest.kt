package cn.flc.bk

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.TrackPage

@RunWith(AndroidJUnit4::class)
class ArtistSinglesApiDeviceTest {
    /** Opt-in public metadata only. Compare ordered identities without logging titles or hashes. */
    @Test fun guestArtistHotAndLatestHaveIndependentPageOrder() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")
        val guest = Catalog.guest
        val name = "周杰伦"
        val singer = matchingArtists(name, guest.searchArtists(name, 1, 10).items).first()
        val size = DISCOVERY_PAGE_SIZE

        fun identities(page: TrackPage): List<Pair<String, String>> {
            assertTrue(page.total >= page.tracks.size)
            assertTrue(page.tracks.all {
                !it.unavailable && it.title.isNotBlank() && it.durationMs >= 0L &&
                    it.toSong().catalogueRequest() != null
            })
            return page.tracks.map { it.albumAudioId to it.hash.lowercase() }
        }

        suspend fun sample(read: suspend (Int) -> TrackPage): List<Pair<String, String>> {
            val first = read(1)
            val keys = identities(first)
            assertTrue(keys.isNotEmpty())
            assertTrue(first.tracks.any { song ->
                song.artistCredits.any { it.id == singer.id || (it.id.isBlank() && it.name == name) } ||
                    (song.artistCredits.isEmpty() && song.artist.contains(name))
            })
            if (first.total > keys.size) {
                val next = identities(read(2))
                // An inferred total can legitimately require a final empty probe.
                assertTrue(first.estimated || next.isNotEmpty())
                assertTrue("Repeated artist page", next != keys)
            }
            return keys
        }

        val hot = sample { guest.artist(singer.id, it, size) }
        val latest = sample { guest.artistSingles(singer.id, it, size) }
        assertTrue("Artist release order matched popularity order", hot != latest)
    }
}
