package cn.flc.bk

import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Playback
import cn.flc.bk.player.SilentPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Two hash-checked silent WAVs already granted by the fixture. Never grant permissions,
 * change the real library or touch any other document in the provider.
 */
@RunWith(AndroidJUnit4::class)
class SilentImportDeviceTest {
    @Test fun retainedDocumentsSurviveRepeatedImportsAndMediaStoreRescans() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                val initial = withTimeout(8_000) { Playback.state.first { it.queue.size == 2 } }
                SilentPair.verify(initial)
                val scope = checkNotNull(Catalog.active.value)
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val uris = initial.queue.map { Uri.parse(checkNotNull(it.uri)) }
                val grants = context.audioGrants()
                check(uris.all { it.toString() in grants }) { "The fixture needs both existing read grants" }
                val db = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
                try {
                    val library = db.library()
                    val picked = context.importAudio(uris + uris.reversed())
                    assertEquals(2, picked.tracks.size)
                    assertEquals(0, picked.failed + picked.denied)
                    context.mergeAudio(library, picked, scope)
                    val original = library.localTracks().associate { it.id to it.uri }
                    assertEquals(2, original.size)
                    context.mergeAudio(library, picked, scope)
                    val scanned = context.scanAudio()
                    check(scanned.size == 2 && scanned.map { it.title }.toSet() == initial.queue.map { it.title }.toSet()) {
                        "Only the two test WAVs may be present"
                    }
                    val result = context.mergeAudio(library, LocalImport(scanned), scope)
                    assertTrue(result, result.contains("已读取 2 首，新增 0 首"))
                    val kept = library.localTracks()
                    assertTrue(original == kept.associate { it.id to it.uri })
                    for (song in kept) {
                        val raw = checkNotNull(song.uri)
                        val candidate = context.reviewAudio(library, song.id, raw, Uri.parse(raw))
                        assertNotNull(candidate.inspected.version)
                        val confirmed = context.inspectAudio(Uri.parse(raw), verifyVersion = true)
                        requireSameAudio(candidate.inspected, confirmed)
                        assertTrue(context.readableLocalAudio(raw, confirmed.version))
                        val alias = context.mappedDocument(raw) ?: checkNotNull(mediaAlias(raw))
                        val indexed = scanned.single { mediaAlias(checkNotNull(it.uri)) == alias }
                        assertEquals(GrantMatch.SAME, context.compareAudioGrant(raw, checkNotNull(indexed.uri)))
                    }
                    assertTrue(scope.isCurrentSession())
                    assertTrue(initial == Playback.state.value)
                    assertTrue(grants == context.audioGrants())
                } finally {
                    db.close()
                }
            }
        }
    }
}
