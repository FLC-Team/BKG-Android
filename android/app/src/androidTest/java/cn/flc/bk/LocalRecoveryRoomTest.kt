package cn.flc.bk

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic references in an in-memory database. No provider, account, network or file access. */
@RunWith(AndroidJUnit4::class)
class LocalRecoveryRoomTest {
    private val old = "content://media/external/audio/media/42"
    private val next = "content://com.example.files/document/43"
    private val original = Track("local:$old", "合成音频", "演唱者", durationMs = 54_123, uri = old)
    private val selected = original.copy(id = "local:$next", uri = next)
    private val scopes = listOf("local", "alpha:liked", "alpha:recent", "beta:liked", "beta:recent", "alpha:hearts")

    private fun isolated(test: suspend Library.() -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            val library = db.library()
            library.save(scopes.map { Entry(it, 41, original) })
            library.test()
        } finally {
            db.close()
        }
    }

    @Test fun onlyTheDeviceRowAndActiveAccountsLocalReferencesMove() = isolated {
        val second = original.copy(id = "local:content://a.example/b", uri = "content://a.example/b")
        save(listOf(Entry("local", 42, second)))
        assertNull(currentLocalUri(original))
        relinkLocal("alpha", original, selected, emptyMap()) { true }
        val restored = original.copy(uri = next)
        assertEquals(listOf(second, restored), localTracks())
        for (key in listOf("alpha:liked", "alpha:recent")) assertEquals(listOf(restored), shelf(key).first())
        for (key in listOf("beta:liked", "beta:recent", "alpha:hearts")) assertEquals(listOf(original), shelf(key).first())
        assertEquals(next, currentLocalUri(original))
        assertNull(currentLocalUri(restored))
        assertNull(currentLocalUri(original.copy(title = "不相干的录音")))
        assertNull(currentLocalUri(original.copy(hash = "private")))
        assertNull(currentLocalUri(original.copy(cloudAudioId = "7")))
        forget("local", original.id)
        assertNull(currentLocalUri(original))
    }

    @Test fun changedIdentityRollsBackEvenAfterAllUpdateStatements() = isolated {
        var checks = 0
        try {
            relinkLocal("alpha", original, selected, emptyMap()) { ++checks == 1 }
            fail("A stale session must not commit")
        } catch (_: CancellationException) {
            assertEquals(2, checks)
        }
        for (key in scopes) assertEquals(listOf(original), shelf(key).first())
    }

    @Test fun collisionsAndChangedRowsAbortWithoutDeletingOrOverwritingEitherRecording() = isolated {
        save(listOf(Entry("local", 50, selected)))
        for (candidate in listOf(original, original.copy(title = "过期预览"))) {
            try {
                relinkLocal("alpha", candidate, selected, emptyMap()) { true }
                fail("A stale preview or duplicate URI was accepted")
            } catch (_: LocalSelectionError) {
                assertEquals(listOf(selected, original), localTracks())
            }
        }
        assertEquals(listOf(original), shelf("alpha:recent").first())
    }

    @Test fun rescanRetainsMissingRowsAndReconcilesOnlyTheCurrentOwnersAliases() = isolated {
        val unrelated = original.copy(id = "local:content://example/8", uri = "content://example/8")
        val update = mergeLocal(listOf(selected, unrelated), mapOf(next to old), setOf(next), "alpha")
        assertEquals(1, update.added)
        assertEquals(next, currentLocalUri(original))
        assertEquals(next, shelf("alpha:liked").first().single().uri)
        assertEquals(old, shelf("beta:liked").first().single().uri)
        mergeLocal(listOf(unrelated), emptyMap(), emptySet(), "alpha")
        assertEquals(2, localTracks().size)
        assertEquals(next, currentLocalUri(original))
        mergeLocal(listOf(original), emptyMap(), emptySet(), "alpha")
        assertNull(currentLocalUri(original))
        assertEquals(old, shelf("alpha:liked").first().single().uri)
    }

    @Test fun partialRescanOfAnOldNumberDoesNotOverwriteAConfirmedMoveOrItsLocalHistory() = isolated {
        relinkLocal("alpha", original, selected, emptyMap()) { true }
        val moved = "content://media/external/audio/media/122"
        val aliases = mapOf(next to moved)
        val report = mergeLocal(listOf(original), aliases, setOf(next), "alpha")
        assertEquals(1, report.conflicts)
        assertEquals(0, report.added)
        assertEquals(next, currentLocalUri(original))
        for (key in listOf("local", "alpha:liked", "alpha:recent")) {
            assertEquals(original.copy(uri = next), shelf(key).first().single())
        }
        for (key in listOf("beta:liked", "beta:recent", "alpha:hearts")) {
            assertEquals(original, shelf(key).first().single())
        }
        val nowVisible = original.copy(id = "local:$moved", uri = moved, artist = "", durationMs = 0)
        val refreshed = mergeLocal(listOf(nowVisible), aliases, emptySet(), "alpha")
        assertEquals(0, refreshed.added)
        assertEquals(original.copy(uri = moved), localTracks().single())
        assertEquals(moved, currentLocalUri(original))
    }

    @Test fun switchingAccountsDuringImportRollsBackTheDeviceAndBothPrivateShelves() = isolated {
        for (lastAllowed in 0..1) {
            var checks = 0
            try {
                mergeLocal(listOf(selected), mapOf(next to old), setOf(next), "alpha") { ++checks <= lastAllowed }
                fail("An obsolete import committed")
            } catch (_: CancellationException) {
                assertEquals(lastAllowed + 1, checks)
            }
            for (key in scopes) assertEquals(listOf(original), shelf(key).first())
            assertNull(currentLocalUri(original))
        }
    }
}
