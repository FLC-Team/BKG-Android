package cn.flc.bk

import cn.flc.bk.player.PlaybackLoadStage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import cn.flc.bk.player.loadingNotice
import org.junit.Assert.*
import org.junit.Test

class OfflineSongPolicyTest {
    private val song = Track("kg:${"c".repeat(32)}:1:8", "示例")
    private val frame = PlaybackState(listOf(song), 0, playing = true, playWhenReady = true, playbackTurn = 1)

    @Test fun delayedReadCannotSupersedeTransportOrQueueChanges() {
        assertTrue(frame.allowsOfflinePick(frame.copy(positionMs = 1200)))
        for (other in listOf(
            frame.copy(playbackTurn = 2), frame.copy(queueRevision = 3), frame.copy(currentIndex = -1),
            frame.copy(pending = song), frame.copy(failed = song), frame.copy(seekRevision = 3),
            frame.copy(interrupted = true), frame.copy(playWhenReady = false)
        )) assertFalse(frame.allowsOfflinePick(other))
    }

    @Test fun onlyConfirmedNonemptyResultsOfferASongPicker() {
        val result = OfflineResult(favorite = OfflineFavorite(12, 11, "示例", 1))
        assertTrue(result.hasMatchedSongs())
        assertFalse(result.copy(loading = true).hasMatchedSongs())
        assertFalse(result.copy(counting = true).hasMatchedSongs())
        assertFalse(result.copy(problem = "读取失败").hasMatchedSongs())
        assertFalse(result.copy(favorite = result.favorite!!.copy(local = 0)).hasMatchedSongs())
    }

    @Test fun equalRowsFromANewFavoriteReadInvalidateTheOldProofAndTheCachedPage() {
        val first = listOf(song)
        val again = listOf(song.copy())
        assertEquals(first, again)
        assertEquals(OfflineFavoriteKey(first), OfflineFavoriteKey(first))
        assertNotEquals(OfflineFavoriteKey(first), OfflineFavoriteKey(again))
        val cache = OfflineMatches("", emptyList(), emptyList(), pinned = first)
        assertNull(cache.restore("", emptyList(), hearts = again))
        assertNotNull(cache.restore("", emptyList(), hearts = first))
    }

    @Test fun strictRequestReportsFileReadEvenWhenACatalogueIdentityIsShown() {
        val next = frame.copy(pending = song, pendingLocalOnly = true, loadStage = PlaybackLoadStage.RESOLVING)
        assertEquals("正在读取文件 · 示例", next.loadingNotice(true))
        assertEquals("正在缓冲音频…", next.copy(loadStage = PlaybackLoadStage.BUFFERING).loadingNotice())
        assertEquals("正在获取音源…", next.copy(localOnly = true, pendingLocalOnly = false).loadingNotice())
    }
}
