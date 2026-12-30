package cn.flc.bk.player

import android.app.ApplicationExitInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PlaybackExitTest {
    private val song = Track("private", "合成样本", uri = "content://fixture/example")
    private val active = PlaybackState(queue = listOf(song), currentIndex = 0,
        playing = true, playWhenReady = true, sessionActive = true)

    private fun decode(
        marker: ByteArray?, reason: Int = ApplicationExitInfo.REASON_LOW_MEMORY,
        process: String? = "test.app", packageUid: Int = 10001, realUid: Int = 10001
    ) = decodePlaybackExit("test.app", 10001, process, packageUid, realUid, marker, reason)

    @Test fun silentRestoreFirstLoadAndClosedServiceHaveNoDisplayableMarker() {
        val loading = active.copy(playing = false, pending = song, loadStage = PlaybackLoadStage.RESOLVING)
        val paused = loading.copy(playWhenReady = false, pending = null, loadStage = null)
        assertEquals(ExitPhase.IDLE, ExitPhase.IDLE.next(loading))
        assertEquals(ExitPhase.IDLE, ExitPhase.IDLE.next(paused))
        assertEquals(ExitPhase.IDLE, ExitPhase.IDLE.next(active.copy(currentIndex = -1)))
        val closed = ExitPhase.PLAYING.next(paused.copy(sessionActive = false))
        assertEquals(ExitPhase.IDLE, closed)
        assertNull(decode(closed.summary()))
        assertEquals(ExitPhase.IDLE, closed.next(loading))
    }

    @Test fun onlyThePlaybackPhaseSurvivesTheFixedSizeSummary() {
        val stage = ExitPhase.IDLE.next(active)
        val waiting = active.copy(playing = false, pending = song)
        assertEquals(ExitPhase.PLAYING, stage)
        assertArrayEquals(stage.summary(), stage.next(active.copy(positionMs = 99_999L, playbackTurn = 3L,
            queue = listOf(Track("other", "另一条记录")), pending = song, error = "fixture")).summary())
        assertEquals(ExitPhase.PAUSED, stage.next(waiting.copy(playWhenReady = false)))
        assertEquals(ExitPhase.FOCUS, stage.next(waiting.copy(interrupted = true,
            loadStage = PlaybackLoadStage.WAITING_FOR_NETWORK)))
        assertEquals(ExitPhase.FOCUS, stage.next(waiting.copy(loadStage = PlaybackLoadStage.WAITING_FOR_FOCUS)))
        assertEquals(ExitPhase.NETWORK, stage.next(waiting.copy(loadStage = PlaybackLoadStage.WAITING_FOR_NETWORK)))
        assertEquals(ExitPhase.BUFFERING, stage.next(waiting.copy(loadStage = PlaybackLoadStage.BUFFERING)))
        assertEquals(ExitPhase.BUFFERING, stage.next(waiting.copy(pending = null, rebuffering = true)))
        assertEquals(ExitPhase.PREPARING, stage.next(waiting))
        for (phase in ExitPhase.entries.filterNot { it == ExitPhase.IDLE }) {
            assertEquals(5, phase.summary().size)
            assertEquals(phase.label, decode(phase.summary())?.phase)
        }
    }

    @Test fun otherProcessesAndMalformedOrUnsupportedSummaryBytesAreIgnored() {
        val marker = ExitPhase.PLAYING.summary()
        assertNull(decode(null))
        assertNull(decode(marker, process = "test.app:service"))
        assertNull(decode(marker, process = null))
        assertNull(decode(marker, packageUid = 10002))
        assertNull(decode(marker, realUid = 10002))
        assertNull(decode(marker.copyOf(4)))
        assertNull(decode(marker.copyOf(6)))
        for (index in marker.indices) {
            assertNull(decode(marker.copyOf().also { it[index] = -1 }))
        }
    }

    @Test fun theSystemReasonDoesNotGuessWhyAudioWasPaused() {
        val marker = ExitPhase.PAUSED.summary()
        assertEquals(PreviousPlaybackExit("已暂停", "系统内存不足"), decode(marker))
        assertEquals("应用无响应", decode(marker, ApplicationExitInfo.REASON_ANR)?.reason)
        assertEquals("应用崩溃", decode(marker, ApplicationExitInfo.REASON_CRASH)?.reason)
        assertEquals("用户请求结束", decode(marker, ApplicationExitInfo.REASON_USER_REQUESTED)?.reason)
        assertEquals("收到终止信号", decode(marker, ApplicationExitInfo.REASON_SIGNALED)?.reason)
        assertEquals("原因未知", decode(marker, Int.MAX_VALUE)?.reason)
    }

    @Test fun changesDuringOneCooldownCoalesceAndClosureInvalidatesTheMarker() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val burst = CompletableDeferred<Unit>()
        val paused = CompletableDeferred<Unit>()
        val source = flow {
            emit(PlaybackState())
            emit(active)
            first.await()
            repeat(100) { emit(active.copy(positionMs = it.toLong())) }
            emit(active.copy(playing = false, interrupted = true))
            emit(active.copy(playing = false, playWhenReady = false))
            burst.complete(Unit)
            paused.await()
            emit(PlaybackState())
        }
        val writes = mutableListOf<PreviousPlaybackExit?>()
        withTimeout(2_000) {
            reportExitChanges(source, cooldown = {
                first.complete(Unit)
                burst.await()
            }) {
                writes.add(decode(it))
                if (writes.size == 2) paused.complete(Unit)
            }
        }
        assertEquals(listOf("播放中", "已暂停", null), writes.map { it?.phase })
    }

    @Test fun systemExceptionsAreBestEffortAndCancellationStillPropagates() = runBlocking {
        val limited = CompletableDeferred<Unit>()
        val attempts = mutableListOf<String?>()
        withTimeout(2_000) {
            reportExitChanges(flow {
                emit(active)
                limited.await()
                emit(active.copy(playing = false, playWhenReady = false))
            }, cooldown = { limited.complete(Unit) }) {
                attempts.add(decode(it)?.phase)
                throw SecurityException("simulated")
            }
        }
        assertEquals(listOf("播放中", "已暂停"), attempts)
        try {
            reportExitChanges(flowOf(active), cooldown = {}) { throw CancellationException("cancelled") }
            fail("Cancelled observer must stop")
        } catch (_: CancellationException) {
            // Cancellation belongs to the caller, not the optional platform query.
        }
    }
}
