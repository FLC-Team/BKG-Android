package cn.flc.bk

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchHistoryDeviceTest {
    /** Verify the real SQLite REPLACE, transaction and rowid ordering in an isolated database. */
    @Test fun keepOnlyTwentySubmittedWordsPerOwnerAndRemoveExactlyOneOrAll() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            val library = database.library()
            library.remember(Keyword("guest", "shared", 100L))
            library.remember(Keyword("other", "shared", 100L))
            repeat(24) { library.remember(Keyword("guest", "word$it", 100L)) }
            val latest = (23 downTo 4).map { "word$it" }
            assertEquals(latest, library.history("guest").first())
            // Removing at the lower level proves the old records were pruned, not just hidden.
            library.removeKeyword("guest", "word23")
            assertEquals(latest.drop(1), library.history("guest").first())
            library.remember(Keyword("guest", "word4", 100L))
            val moved = library.history("guest").first()
            assertEquals(19, moved.size)
            assertEquals("word4", moved.first())
            library.forgetSearch("guest", "word4")
            assertEquals(18, library.history("guest").first().size)
            library.clearHistory("guest")
            assertTrue(library.history("guest").first().isEmpty())
            assertEquals(listOf("shared"), library.history("other").first())
        } finally {
            database.close()
        }
    }

    @Test fun singleDeleteDoesNotRevealHiddenRowsFromLegacyVersions() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            val library = database.library()
            repeat(25) { library.insertKeyword(Keyword("fixture", "item$it", it.toLong())) }
            library.forgetSearch("fixture", "item19")
            assertEquals((24 downTo 5).filterNot { it == 19 }.map { "item$it" }, library.history("fixture").first())
        } finally {
            database.close()
        }
    }
}
