package cn.flc.bk

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException
import uniffi.bk_core.BkClient

@RunWith(AndroidJUnit4::class)
class NativeSmokeTest {
    @Test fun guestCannotReadOrWriteAccountActions() = runBlocking {
        // An isolated guest has no account, so each entry point must stop before networking.
        val client = BkClient("isolated-test")
        suspend fun denied(block: suspend BkClient.() -> Unit) {
            try {
                client.block()
                fail("Guest account operation accepted")
            } catch (_: ApiException.Denied) {
                // Verify the typed UniFFI failure, including nullable profile fields.
            }
        }
        try {
            denied { userProfile() }
            denied { updateProfile("sample", null, null, null) }
            denied { setArtistFollow("1", true) }
            denied { uploadPlayHistory("1", 1L) }
        } finally { client.close() }
    }

    @Test fun bindingLifetimeAndError() = runBlocking {
        repeat(15) {
            val client = BkClient("isolated-test")
            try {
                try {
                    client.search(" ", 1, 5)
                    fail("Invalid query was accepted")
                } catch (_: ApiException.InvalidInput) {
                    // A typed error must reach Kotlin, including on repeated client creation.
                }
            } finally { client.close() }
        }
    }

    @Test fun isolatedLibrary() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = androidx.room.Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            val library = database.library()
            library.remember(Keyword("alpha", "test-a"))
            library.remember(Keyword("beta", "test-b"))
            library.clearHistory("beta")
            assertTrue(library.history("beta").first().isEmpty())
            assertEquals(listOf("test-a"), library.history("alpha").first())
            val rows = List(1024) { n -> Entry("local", 1024L - n, cn.flc.bk.player.Track("local:$n", "sample $n")) }
            library.save(rows)
            library.save(rows)
            assertEquals(rows.map { it.track }, library.shelf("local").first())
        } finally { database.close() }
    }

    /** Explicit opt-in. Verify the binding on the actual Android runtime, never open a returned stream. */
    @Test fun guestMetadata() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")
        val client = Catalog.guest
        val task = async(start = CoroutineStart.UNDISPATCHED) { client.search("雨声", 1, 20) }
        task.cancelAndJoin()
        assertTrue(task.isCancelled)
        val result = client.search("雨声", 1, 20)
        val first = result.tracks.first { it.privilege == 0 }
        val tiers = client.qualityInfo(first)
        assertEquals(listOf("128", "320", "flac", "high"), tiers.map { it.quality })
        val sizes = tiers.count { it.sizeBytes > 0 }
        val formats = tiers.count { it.format.isNotBlank() }
        android.util.Log.i("BKTest", "guest states=${tiers.map { it.state }} formats=$formats sizes=$sizes")
        assertTrue("No catalogue variants", formats > 0 || sizes > 0)
        val lookup = result.tracks.first { it.albumAudioId.toLongOrNull()?.let { id -> id > 0 } == true }
        val byId = client.qualityInfo(lookup.copy(hash = ""))
        assertEquals(tiers.map { it.quality }, byId.map { it.quality })
        assertTrue("No variants by ID", byId.any { it.format.isNotBlank() || it.sizeBytes > 0 })
        val access = try {
            val grant = client.resolve(first, "128")
            when (grant.access) {
                "preview" -> { assertTrue(grant.url.isEmpty()); "preview" }
                "restricted" -> { assertTrue(grant.url.isEmpty() && grant.quality.isEmpty()); "restricted" }
                "full" -> { assertTrue(grant.url.startsWith("https://")); "full" }
                else -> error("unknown permission type")
            }
        } catch (_: ApiException.Denied) { "denied" }
        android.util.Log.i("BKTest", "guest search=ok authorization=$access")
        assertTrue(client.ranks().isNotEmpty())
    }

    @Test fun pinnedHeartsAndTenRecentSheetsAreIndependentPerOwner() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = androidx.room.Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            val db = database.library()
            val song = cn.flc.bk.player.Track("kg:synthetic", "Sample")
            val rows = listOf("101", "102").map { song.copy(fileId = it).asPlaylistRow() }
            db.saveAccountSheet("alpha", "10", "A", "", false, rows)
            db.saveAccountSheet("alpha", "10", "我喜欢", "", true, rows)
            db.saveAccountSheet("beta", "10", "我喜欢", "", true, rows.reversed())
            assertTrue(db.sheets("alpha").isEmpty())
            assertTrue(db.shelf("alpha:sheet:USER:10").first().isEmpty())
            for (index in 11..22) db.saveAccountSheet("alpha", index.toString(), "Test", "", false, rows)
            val recent = db.sheets("alpha")
            assertEquals(10, recent.size)
            assertTrue(db.sheets("beta").isEmpty())
            assertEquals(rows, db.shelf("alpha:hearts").first())
            db.removeAccountSheet("alpha", recent.first().substringAfterLast(':'))
            assertTrue(db.shelf(recent.first()).first().isEmpty())
            assertEquals(9, db.sheets("alpha").size)
            db.saveAccountSheet("alpha", "10", "我喜欢", "", true, emptyList())
            assertTrue(db.shelf("alpha:hearts").first().isEmpty())
            assertEquals(rows.reversed(), db.shelf("beta:hearts").first())
        } finally { database.close() }
    }
}
