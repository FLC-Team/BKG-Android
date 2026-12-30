package cn.flc.bk

import cn.flc.bk.player.QueueLibraryAction.*
import cn.flc.bk.player.QueueMembership
import cn.flc.bk.player.Track
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.AccountPlaylist

class QueueCollectionTest {
    private val hash = "ac".repeat(16)
    private val song = Track("kg:$hash:18:22", "圆形", hash = hash, audioId = "18", albumId = "22")
    private val file = Track("local:11", "三角形", uri = "content://fixture/11")
    private val drive = Track("cloud:8", "方形", hash = hash, cloudAudioId = "8")
    private val target = AccountPlaylist("21", "99", "21", "g", "我喜欢", "", "favorite", true, true, false)
    private val library = AccountMusic(lists = listOf(target), loaded = true, heartId = "99")
    private val empty = LibraryRead(emptyList<Track>())

    @Test fun guestFavoritesCoverEveryOccurrenceYetKeepDistinctRecordingsSeparate() {
        val guest = QueueCollection(LibraryRead(listOf(song)), null, offline = true)
        val one = song.copy(fileId = "1").asPlaylistRow()
        val two = song.copy(fileId = "2").asPlaylistRow()
        assertNotEquals(one.id, two.id)
        listOf(song, one, two).forEach {
            assertEquals(QueueMembership(local = true), guest.membership(it))
            assertTrue(guest.membership(it).allows(UnlikeLocal))
        }
        assertEquals(QueueMembership(local = false), guest.membership(song.copy(id = "kg:$hash:18:23", albumId = "23")))
        assertEquals(QueueMembership(), guest.membership(song.copy(id = "restricted:2")))
    }

    @Test fun onlyCatalogMusicHasAccountActions() {
        val collection = QueueCollection(empty, library, offline = false)
        assertEquals(QueueMembership(false, false, allowAdd = true, favoriteId = "99"), collection.membership(song))
        for (recording in listOf(
            file, drive, song.copy(hash = null), song.copy(uri = file.uri),
            song.copy(albumId = "99"), song.copy(cloudAudioId = "8"), song.copy(hash = "b".repeat(32))
        )) {
            val row = collection.membership(recording)
            assertEquals(QueueMembership(local = false), row)
            assertFalse(row.allows(ReviewCloud))
            assertFalse(row.allows(AddToPlaylist))
        }
    }

    @Test fun changingBoundPlaylistRetiresOldActionsEvenWhenBothHeartsAreClear() {
        val next = library.copy(heartId = "77", lists = listOf(target.copy(listId = "77")))
        val shown = QueueCollection(empty, library, false).membership(song)
        val current = QueueCollection(empty, next, false).membership(song)
        assertTrue(shown.allows(LikeCloud) && current.allows(LikeCloud))
        assertNotEquals(shown, current)
    }

    @Test fun cloudUsesAConfirmedHashWhileLocalLikesFollowTheExactRecording() {
        val snapshot = library.copy(hearts = listOf(song), hashes = setOf(hash))
        val current = QueueCollection(empty, snapshot, offline = false)
        val entry = song.copy(id = "kg:$hash:18:44:entry:7", hash = hash.uppercase(), albumId = "44", fileId = "7")
        val result = current.membership(entry)
        assertTrue(result.allows(UnlikeCloud))
        assertFalse(result.allows(LikeCloud))
        assertTrue(result.allows(LikeLocal))
        assertTrue(result.allows(AddToPlaylist))
        val changed = QueueCollection(LibraryRead(listOf(song)), library, false).membership(song)
        assertFalse(changed.allows(UnlikeCloud))
        assertFalse(changed.allows(LikeLocal))
    }

    @Test fun pendingOrOfflineStateOffersReviewWithoutAcceptingOldChanges() {
        val locked = listOf(
            library.copy(busy = true),
            library.copy(loaded = false),
            library.copy(pending = PlaylistCheck(ChangeType.DELETE, "7"))
        ).map { QueueCollection(empty, it, false) } + QueueCollection(empty, library, true)
        locked.forEach {
            val row = it.membership(song)
            assertEquals(QueueMembership(local = false, reviewCloud = true), row)
            assertTrue(row.allows(ReviewCloud))
            assertFalse(row.allows(AddToPlaylist))
            assertFalse(row.allows(LikeCloud))
            assertFalse(row.allows(UnlikeCloud))
        }
        // A loaded directory can contain editable personal playlists without an identified favorite.
        val unbound = QueueCollection(empty, library.copy(heartId = null), false).membership(song)
        assertTrue(unbound.allows(ReviewCloud))
        assertTrue(unbound.allows(AddToPlaylist))
        val readOnly = library.copy(lists = listOf(target.copy(canEdit = false)))
        assertFalse(QueueCollection(empty, readOnly, false).membership(song).allows(LikeCloud))
    }

    @Test fun aFailedLocalReadCannotMutateStaleHeartsOrBlockKnownAccountActions() {
        val failure = LibraryRead(listOf(song), LibraryIssue("本机喜欢", true, CompletableDeferred()))
        val row = QueueCollection(failure, library, false).membership(song)
        assertTrue(row.allows(ReloadLocal))
        assertFalse(row.allows(UnlikeLocal))
        assertFalse(row.allows(LikeLocal))
        assertTrue(row.allows(LikeCloud))
        val loading = QueueCollection(LibraryRead(), null, true).membership(song)
        assertEquals(QueueMembership(), loading)
        assertFalse(loading.allows(ReloadLocal))
    }
}
