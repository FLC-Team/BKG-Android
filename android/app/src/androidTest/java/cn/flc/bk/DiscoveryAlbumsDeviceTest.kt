package cn.flc.bk

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in guest smoke test. Read only the public album catalog, without rendering or fetching covers. */
@RunWith(AndroidJUnit4::class)
class DiscoveryAlbumsDeviceTest {
    @Test fun guestCanReadEachNewAlbumRegionThroughTheAndroidBinding() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")
        val session = withTimeout(5000) { Catalog.active.filterNotNull().first() }
        assumeTrue(session.login == null)
        val summaries = mutableListOf<String>()
        val pages = mutableListOf<List<String>>()
        for (region in AlbumRegion.entries) {
            assumeTrue(Catalog.active.value === session)
            val page = Catalog.guest.newAlbumsByRegion(region.code, 1, DISCOVERY_PAGE_SIZE)
            val ids = page.items.map { it.id }
            assertTrue(region.code, page.rawCount >= ids.size)
            assertTrue(region.code, page.total >= page.rawCount)
            assertTrue(region.code, page.items.all { safeId(it.id) && it.title.isNotBlank() })
            if (ids.isEmpty()) {
                assertEquals(region.code, 0, page.rawCount)
                assertEquals(region.code, 0, page.total)
            }
            pages += ids
            summaries += "${region.code}=${ids.size}/${page.rawCount}"
        }
        Log.i("BKTest", "album regions " + summaries.joinToString())
        assertEquals(4, pages.size)
        assertTrue("No public albums in any region", pages.any { it.isNotEmpty() })
        // Small catalogs may overlap. Four full, byte-for-byte identical ID sequences suggest
        // that every request fell back to the default region.
        assertTrue("All four regions returned the same full page",
            pages.any { it.size < DISCOVERY_PAGE_SIZE } || pages.distinct().size > 1)
    }
}
