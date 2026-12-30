package cn.flc.bk.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class IdleLyricsTest {
    private val song = Track("sample", "播放样本")
    private val active = PlaybackState(
        listOf(song, song), currentIndex = 0, sessionActive = true, playbackTurn = 8,
        playing = true, playWhenReady = true, actualFormat = "示例档位"
    )

    @Test fun requiresConfirmedPlaybackWithoutPendingInterruptionsOrFailure() {
        assertNotNull(active.idleLyricsTarget())
        listOf(
            active.copy(sessionActive = false), active.copy(playbackTurn = 0),
            active.copy(currentIndex = -1), active.copy(currentIndex = 2),
            active.copy(playing = false), active.copy(playWhenReady = false),
            active.copy(interrupted = true), active.copy(pending = song),
            active.copy(changingQuality = true), active.copy(failed = song),
            active.copy(error = "样本错误")
        ).forEach { assertNull(it.idleLyricsTarget()) }
    }

    @Test fun repeatedRecordingsAndSourceChangesResetButClockAndQueueTailAreIgnored() {
        val target = active.idleLyricsTarget()
        assertEquals(target, active.copy(positionMs = 57_123, durationMs = 88_000,
            queue = listOf(song), lowPower = true).idleLyricsTarget())
        assertNotEquals(target, active.copy(currentIndex = 1).idleLyricsTarget())
        assertNotEquals(target, active.copy(playbackTurn = 9).idleLyricsTarget())
        assertNotEquals(target, active.copy(actualFormat = "另一档位").idleLyricsTarget())
        assertNotEquals(target, active.copy(queue = listOf(song.copy(id = "other"))).idleLyricsTarget())
    }

    @Test fun inputAtTheLastMillisecondDefersTheDeadlineWithoutPollingOrNewJobs() = runBlocking {
        val waits = mutableListOf<Long>()
        lateinit var timer: IdleDelay
        var now = 321L
        timer = IdleDelay(object : IdleTime {
            override fun now() = now
            override suspend fun sleep(ms: Long) {
                waits.add(ms)
                if (waits.size == 1) {
                    now += ms - 1
                    repeat(100) { timer.reset() }
                    now++
                } else now += ms
            }
        })
        timer.await()
        assertEquals(listOf(60_000L, 59_999L), waits)
        assertEquals(120_320L, now)
    }

    @Test fun cancellationDiscardsTheOldDeadlineAndTheNextVisitGetsAFullMinute() = runBlocking {
        val release = CompletableDeferred<Unit>()
        var now = 0L
        val waits = mutableListOf<Long>()
        val timer = IdleDelay(object : IdleTime {
            override fun now() = now
            override suspend fun sleep(ms: Long) {
                waits += ms
                release.await()
                now += ms
            }
        })
        var opened = false
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            timer.await()
            opened = true
        }
        now += 59_999L
        first.cancelAndJoin()
        release.complete(Unit)
        assertFalse(opened)
        timer.await()
        assertEquals(listOf(60_000L, 60_000L), waits)
        assertEquals(119_999L, now)
    }
}
