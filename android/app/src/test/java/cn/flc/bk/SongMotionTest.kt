package cn.flc.bk

import cn.flc.bk.player.QueueLibraryAction.*
import org.junit.Assert.*
import org.junit.Test

class SongMotionTest {
    @Test fun rowRevealRequiresAnEditAsWellAsDifferentResults() {
        val changes = SongEdits()
        val initial = Any()
        val filtered = Any()
        assertFalse(changes.replace(SongOrder.Original, "", false, initial))
        assertFalse(changes.replace(SongOrder.Ascending, "", false, initial))
        assertFalse(changes.replace(SongOrder.Ascending, "", false, Any()))
        assertTrue(changes.replace(SongOrder.Descending, "", false, Any()))
        assertTrue(changes.replace(SongOrder.Descending, "合成", false, filtered))
        assertFalse(changes.replace(SongOrder.Descending, "合成示例", false, filtered))
        assertTrue(changes.replace(SongOrder.Descending, "合成示例", true, Any()))
        assertFalse(changes.replace(SongOrder.Descending, "合成示例", true, Any()))
        assertFalse(SongEdits().replace(SongOrder.Descending, "合成示例", true, filtered))
    }

    @Test fun disabledAndPendingStatesAreNotConfirmations() {
        val memory = ConfirmedHeart()
        fun receive(value: SongFavorites.Heart) = memory.changed(value).also { memory.record(value) }
        val like = SongFavorites.Heart(false, LikeLocal)
        val unlike = SongFavorites.Heart(true, UnlikeLocal)
        assertFalse(receive(like))
        assertFalse(receive(SongFavorites.Heart(false, null, updating = true)))
        assertFalse(receive(like)) // failed write
        assertFalse(receive(SongFavorites.Heart(true, null, updating = true)))
        assertTrue(receive(unlike))
        assertFalse(receive(unlike))
        assertTrue(receive(like))
        assertFalse(receive(SongFavorites.Heart(true, UnlikeCloud))) // another store
        assertFalse(receive(SongFavorites.Heart(true, null, updating = true)))
        assertTrue(receive(SongFavorites.Heart(false, LikeCloud)))
        assertTrue(receive(SongFavorites.Heart(true, UnlikeCloud)))
        assertFalse(receive(SongFavorites.Heart(false, null))) // unavailable or pending review
        assertFalse(receive(SongFavorites.Heart(false, LikeCloud)))
    }
}
