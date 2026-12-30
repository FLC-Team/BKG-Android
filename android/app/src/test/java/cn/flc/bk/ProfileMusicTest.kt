package cn.flc.bk

import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.AccountPlaylist

class ProfileMusicTest {
    private fun playlist(id: String, kind: String) =
        AccountPlaylist("1", id, "1", "public-$id", "示例$id", "", kind, false, true, true)

    private fun saved(key: String, count: Int) = OfflineList(SavedSheet(key, "示例", "", 1), count)

    @Test fun profileKeepsVisitOrderAndSeparatesAccountAndPublicCounts() {
        val account = AccountMusic(
            lists = listOf(playlist("7", "created"), playlist("0", "collected"), playlist("8", "favorite")),
            hearts = listOf(Track("kg:1", "示例")), loaded = true
        )
        val snapshots = listOf(
            saved("owner:sheet:PLAYLIST:7", 23), saved("other:sheet:USER:7", 44),
            saved("owner:sheet:ALBUM:2", 10), saved("owner:sheet:USER:8", 1),
            saved("owner:sheet:USER:7", 5)
        )
        val lists = profileLists("owner", account, snapshots)
        assertEquals(2, lists.total)
        assertEquals(5, lists.offlineCount)
        assertEquals(listOf(23, 5), lists.recent?.map { it.savedCount })
        assertEquals(5, lists.created?.single()?.savedCount)
        assertEquals("0", lists.collected?.single()?.link?.card?.id)
        assertNull(lists.collected?.single()?.savedCount)
        assertEquals(lists, profileLists("owner", account.copy(loaded = false, message = "刷新失败"), snapshots))
    }

    @Test fun unknownCountsRemainUnknownAndGuestsOnlySeePublicPlaylists() {
        val waiting = profileLists("user", AccountMusic(), null)
        assertNull(waiting.total)
        assertNull(waiting.offlineCount)
        assertNull(waiting.recent)
        assertNull(waiting.created)
        val guest = profileLists("guest", null, listOf(
            saved("guest:sheet:USER:1", 10), saved("guest:sheet:PLAYLIST:1", 7),
            saved("other:sheet:PLAYLIST:9", 41)
        ))
        assertEquals(1, guest.total)
        assertEquals(Kind.PLAYLIST, guest.recent?.single()?.link?.kind)
        assertNull(guest.collected)
        assertEquals(0, profileLists("user", AccountMusic(loaded = true), emptyList()).total)
    }
}
