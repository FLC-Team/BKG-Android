package cn.flc.bk

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo

/** Exercise the real detail stack without launching a player, composing a lookup or loading a page. */
@RunWith(AndroidJUnit4::class)
class PlayerArtistNavigationDeviceTest {
    private val one = SongArtist("同名", "21")
    private val two = SongArtist("同名", "22")
    private val group = SongArtist("甲 & 乙")
    private val guestSinger = SongArtist("丙")
    private val first = Track("kg::18:32:entry:8", "样本", "同名", audioId = "18", albumId = "32",
        fileId = "8", artists = listOf(one))
    private val second = first.copy(id = "kg::18:32:entry:9", fileId = "9",
        artists = listOf(one, two, group, guestSinger))
    private val live = PlaybackState(listOf(first, second), currentIndex = 0, playbackTurn = 7)

    /** Keep the store private to this test. Cancel loading before the first navigation. */
    private fun withGuestBrowser(block: suspend BrowseModel.() -> Unit) = runBlocking {
        val active = withTimeout(5000) { Catalog.active.filterNotNull().first() }
        assumeTrue(active.login == null)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        withContext(Dispatchers.Main.immediate) {
            assumeTrue(active.isCurrentSession())
            val host = BrowserHost(app)
            try {
                val model = host.browser(active)
                model.viewModelScope.cancel()
                assertFalse(model.viewModelScope.isActive)
                model.open(Sheet(Kind.PLAYLIST, CollectionInfo("fixture", "合成歌单", "")), filter = "样本")
                model.detail = Results(live.queue, page = 1, total = live.queue.size)
                model.block()
            } finally {
                host.viewModelStore.clear()
            }
        }
    }

    @Test fun currentAndQueuedCreditsKeepExactIdsAndRestoreFilteredParentAfterFailure() = withGuestBrowser {
        val parent = checkNotNull(catalogPage)
        val rows = detail
        parent.songIndex = 1
        parent.songOffset = 17
        parent.songAnchor = second.id
        assertEquals(first.recordingId, second.recordingId)
        for ((song, artist) in listOf(first to one, second to two, second to one)) {
            assertTrue(openPlayerArtist(song, artist, inQueue = song === second, live = live))
            val destination = checkNotNull(sheet)
            assertEquals(Kind.ARTIST, destination.kind)
            assertEquals(artist.id, destination.item.id)
            assertEquals(artist.name, destination.item.title)
            assertNull(songInfo)
            assertEquals("", information?.artistName.orEmpty())
            detail = Results(error = "合成加载失败")
            backSheet()
            assertSame(parent, catalogPage)
            assertEquals(rows, detail)
            assertEquals("样本", parent.filter)
            assertEquals(1, parent.songIndex)
            assertEquals(17, parent.songOffset)
            assertEquals(second.id, parent.songAnchor)
        }
        backSheet()
        assertNull(catalogPage)
    }

    @Test fun nameOnlyLookupBelongsToOneInvocationAndNeverReplacesOpenInformation() = withGuestBrowser {
        val parent = checkNotNull(catalogPage)
        // False keeps the queue/player open while the information dialog handles the lookup.
        assertFalse(openPlayerArtist(second, group, true, live))
        assertSame(second, songInfo)
        assertEquals(group.name, information?.artistName.orEmpty())
        assertFalse(openPlayerArtist(second, guestSinger, true, live))
        assertFalse(openPlayerArtist(first, one, false, live))
        assertSame(second, songInfo)
        assertEquals(group.name, information?.artistName.orEmpty())
        songInfo = null
        assertEquals("", information?.artistName.orEmpty())
        assertFalse(openPlayerArtist(second, guestSinger, false, live.copy(currentIndex = 1)))
        assertSame(second, songInfo)
        assertEquals(guestSinger.name, information?.artistName.orEmpty())
        songInfo = second
        assertSame(second, songInfo)
        assertEquals("", information?.artistName.orEmpty())
        songInfo = null
        songInfo = first
        assertSame(first, songInfo)
        assertEquals("", information?.artistName.orEmpty())
        assertSame(parent, catalogPage)
    }

    @Test fun delayedNameMatchWaitsForResumeAndChecksTheExactVisit() = withGuestBrowser {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val registry = owner.lifecycle
        val response = listOf(CollectionInfo("55", guestSinger.name, ""))
        var opens = 0
        suspend fun delayed(reopen: Boolean) = coroutineScope {
            registry.currentState = Lifecycle.State.CREATED
            songInfo = second
            val visit = checkNotNull(information)
            visit.artistName = guestSinger.name
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                registry.deliverArtists(response, { viewing(visit) }) {
                    assertEquals(response, it)
                    opens++
                }
            }
            assertTrue(job.isActive)
            if (reopen) {
                songInfo = second
                assertEquals("", information?.artistName)
                assertFalse(viewing(visit))
            }
            registry.currentState = Lifecycle.State.RESUMED
            withTimeout(5000) { job.join() }
        }
        delayed(true)
        assertEquals(0, opens)
        delayed(false)
        assertEquals(1, opens)
        registry.currentState = Lifecycle.State.DESTROYED
    }

    @Test fun unconfirmedStaleOrPrivateRowsAndUnrelatedCreditsCannotNavigate() = withGuestBrowser {
        val parent = checkNotNull(catalogPage)
        val rows = detail
        fun reject(song: Track, artist: SongArtist, queued: Boolean, playback: PlaybackState) {
            assertFalse(openPlayerArtist(song, artist, queued, playback))
            assertNull(songInfo)
            assertEquals("", information?.artistName.orEmpty())
            assertSame(parent, catalogPage)
            assertEquals(rows, detail)
        }
        val failure = PlaybackState(failed = second, error = "合成失败")
        reject(second, two, false, failure)
        reject(second, group, true, failure)
        reject(second, two, false, live.copy(pending = second))
        reject(second, group, false, live.copy(failed = second, error = failure.error))
        reject(first, one, false, live.copy(currentIndex = 1))
        reject(second, one, true, live.copy(queue = listOf(first)))
        val changed = second.copy(artists = listOf(one))
        reject(second, group, true, live.copy(queue = listOf(first, changed)))
        for (forged in listOf(two, one.copy(name = "另一人"), SongArtist(one.name), group)) {
            reject(first, forged, false, live)
        }
        for (song in listOf(second.copy(id = "local:1", uri = "content://fixture/1"),
            second.copy(id = "cloud:1", cloudAudioId = "9"), second.copy(id = "restricted:1:2"),
            second.copy(cloudName = "合成私有文件"), second.copy(audioId = "99"))) {
            val state = PlaybackState(listOf(song), 0)
            reject(song, two, false, state)
            reject(song, group, true, state)
        }
        prompt = PlaylistPrompt.Favorite
        reject(first, one, false, live)
        prompt = null
        lyricLibrary = cn.flc.bk.lyrics.LyricTarget.playing(first)
        reject(second, group, true, live)
        lyricLibrary = null
        assertTrue(openPlayerArtist(first, one, false, live))
    }
}
