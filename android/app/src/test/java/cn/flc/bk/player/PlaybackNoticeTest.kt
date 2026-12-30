package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackNoticeTest {
    private val active = Track("first", "已确认")
    private val next = Track("second", "待播")
    private val shown = PlaybackState(listOf(active, next), 0, pending = next,
        loadStage = PlaybackLoadStage.RESOLVING, actualFormat = "FLAC")

    @Test fun incomingTitleOnlyAppearsOnSurfacesThatKeepTheConfirmedSong() {
        assertEquals("正在核对本机文件 · 待播", shown.copy(loadStage = PlaybackLoadStage.CHECKING_LOCAL).loadingNotice(true))
        assertEquals("正在获取音源…", shown.loadingNotice())
        assertEquals("正在获取音源 · 待播", shown.loadingNotice(true))
        val file = shown.copy(pending = next.copy(uri = "content://sample/audio"))
        assertEquals("正在读取文件…", file.loadingNotice())
        assertEquals("正在缓冲音频 · 待播", file.copy(loadStage = PlaybackLoadStage.BUFFERING).loadingNotice(true))
        assertNull(shown.copy(pending = null).loadingNotice())
        assertEquals("正在准备…", shown.copy(loadStage = null).loadingNotice())
    }

    @Test fun stalledStreamDoesNotBecomeACandidateOrReplaceTheConfirmedQuality() {
        val stalled = shown.copy(pending = null, loadStage = null, playWhenReady = true,
            sessionActive = true, rebuffering = true)
        assertEquals("正在缓冲…", stalled.loadingNotice())
        assertEquals("正在缓冲…", stalled.loadingNotice(withTitle = true))
        assertEquals("实际音质 · FLAC", stalled.qualityStatus(active))
        assertNull(stalled.copy(rebuffering = false, playing = true).loadingNotice())
        assertNull(stalled.copy(rebuffering = false, playWhenReady = false).loadingNotice())
        assertNull(stalled.copy(interrupted = true).loadingNotice())
        assertNull(stalled.copy(failed = active, error = "等待超时").loadingNotice())
        assertNull(PlaybackState(rebuffering = true).loadingNotice())
        assertEquals("正在缓冲音频 · 待播", stalled.copy(pending = next,
            loadStage = PlaybackLoadStage.BUFFERING).loadingNotice(withTitle = true))
    }

    @Test fun qualityOfTheConfirmedSourceDoesNotLeakIntoItsReplacement() {
        assertTrue(shown.qualityStatus(active).contains("FLAC"))
        assertEquals("正在获取音源，实际音质待确认", shown.qualityStatus(next))
        val repeat = shown.copy(pending = active, localMatch = true, loadStage = PlaybackLoadStage.BUFFERING)
        assertEquals("正在缓冲音频，实际音质待确认", repeat.qualityStatus(active))
        val change = repeat.copy(changingQuality = true)
        assertEquals("正在切换音质…", change.loadingNotice())
        assertEquals("正在切换音质 · 正在缓冲音频", change.qualityStatus(active))
        val committed = repeat.copy(pending = null, loadStage = null)
        assertEquals("本机文件 · FLAC", committed.qualityStatus(active))
    }
}
