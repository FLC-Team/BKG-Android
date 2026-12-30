package cn.flc.bk

import cn.flc.bk.player.Track
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.ApiException

class DailyRefreshTest {
    private val date = LocalDate.of(2026, 12, 31)
    private fun songs(text: String) = Results(listOf(Track(text, text)), total = 1, page = 1)

    @Test fun midnightFollowsTheCivilClockAcrossShortAndLongDays() {
        val zone = ZoneId.of("America/New_York")
        assertEquals(23 * 3600000L, untilNextDay(LocalDate.of(2026, 3, 8).atStartOfDay(zone)))
        assertEquals(25 * 3600000L, untilNextDay(LocalDate.of(2026, 11, 1).atStartOfDay(zone)))
        assertEquals(1L, untilNextDay(ZonedDateTime.of(2026, 12, 31, 23, 59, 59, 999999999, zone)))
    }

    @Test fun previewAndDetailShareOneRequestAndRefreshErrorsRetainRows() = runBlocking {
        var count = 0
        val gate = CompletableDeferred<Unit>()
        val feed = DailyFeed(this, { true }, { date }) {
            count++
            gate.await()
            if (count > 1) error("读取失败")
            songs("当日")
        }
        val first = feed.load()
        assertSame(first, feed.load(refresh = true))
        gate.complete(Unit)
        assertEquals(songs("当日"), first.await().getOrThrow())
        assertFalse(feed.changeDay())
        assertSame(first, feed.load())
        assertTrue(feed.load(refresh = true).await().isFailure)
        assertEquals(2, count)
        assertEquals("读取失败", feed.data.error)
        assertFalse(feed.data.loading)
        assertEquals(songs("当日").tracks, feed.data.tracks)
    }

    @Test fun dateCanChangeWhileOfflineOrBeforeTheMidnightBroadcast() = runBlocking {
        var day = date
        val gate = CompletableDeferred<Unit>()
        val feed = DailyFeed(this, { true }, { day }) {
            val requested = day
            gate.await()
            songs(requested.toString())
        }
        val prior = feed.load()
        yield()
        day = date.plusDays(1)
        gate.complete(Unit)
        assertTrue(prior.await().isFailure)
        assertEquals(0, feed.data.count)
        assertFalse(feed.accepts(date.toString()))
        assertTrue(feed.changeDay())
        assertEquals(Results(), feed.data)
        assertEquals(songs(day.toString()), feed.load().await().getOrThrow())
        day = date.minusDays(2)
        assertTrue(feed.changeDay())
        assertEquals(0, feed.data.count)
    }

    @Test fun aTruncatedRefreshDoesNotReplaceTheLastDailySelection() = runBlocking {
        var next = songs("完整")
        val feed = DailyFeed(this, { true }, { date }) { next }
        feed.load().await()
        next = songs("缺页").copy(total = 2)
        assertTrue(feed.load(refresh = true).await().isFailure)
        assertEquals(songs("完整").tracks, feed.data.tracks)
        next = Results(page = 1)
        assertEquals(next, feed.load(refresh = true).await().getOrThrow())
    }

    @Test fun cancelledOldReadCannotPublishEvenIfClockReturnsToTheSameDate() = runBlocking {
        var day = date
        var count = 0
        val gate = CompletableDeferred<Unit>()
        val feed = DailyFeed(this, { true }, { day }) {
            if (++count == 1) {
                withContext(NonCancellable) { gate.await() }
                songs("迟到")
            } else songs("最新")
        }
        val previous = feed.load()
        yield()
        day = date.plusDays(1)
        feed.changeDay()
        day = date
        feed.changeDay()
        feed.load().await()
        gate.complete(Unit)
        previous.join()
        assertTrue(previous.isCancelled)
        assertEquals(songs("最新"), feed.data)
    }

    @Test fun replacedAccountCannotPublishOrRetry() = runBlocking {
        var current = true
        val feed = DailyFeed(this, { current }, { date }) { current = false; songs("旧账号") }
        val queued = mutableListOf<VisibleRead>()
        val reads = ReconnectReads(this, { current }) { queued.add(it) }
        reads.observe(false)
        runCatching { reads.read(VisibleRead.DAILY) { fail() } }
        val task = feed.load()
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(0, feed.data.count)
        assertFalse(feed.accepts(date.toString()))
        reads.observe(true)
        yield()
        assertTrue(queued.isEmpty())
    }

    @Test fun onlyAffectedReadsResumeOnceAndNeverReopenAnAbandonedSheet() = runBlocking {
        val queued = mutableListOf<VisibleRead>()
        val reads = ReconnectReads(this, { true }) { queued.add(it) }
        reads.observe(false)
        repeat(2) {
            assertTrue(runCatching { reads.read(VisibleRead.CHARTS) { fail() } }.isFailure)
        }
        runCatching { reads.read(VisibleRead.TRACKS) { fail() } }
        reads.forget(VisibleRead.TRACKS)
        reads.observe(true)
        reads.observe(true)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(VisibleRead.CHARTS), queued)
        reads.observe(false)
        reads.observe(true)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(1, queued.size)
    }

    @Test fun interruptedBackgroundReadIsDeferredButPermissionAndRateErrorsAreNotRetried() = runBlocking {
        val queued = mutableListOf<VisibleRead>()
        val reads = ReconnectReads(this, { true }) { queued.add(it) }
        reads.observe(true)
        reads.stop()
        runCatching { reads.read(VisibleRead.DAILY) { throw IllegalStateException("网络", ApiException.Network()) } }
        runCatching { reads.read(VisibleRead.TRACKS) { throw IllegalStateException("拒绝", ApiException.Denied()) } }
        runCatching { reads.read(VisibleRead.ISSUES) { throw IllegalStateException("稍后", ApiException.RateLimited()) } }
        assertTrue(queued.isEmpty())
        reads.observe(true)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(VisibleRead.DAILY), queued)
    }

    @Test fun hiddenDailyWaitsForAVisitAndNewerSuccessCancelsPendingReconnect() = runBlocking {
        var attempts = 0
        val feed = DailyFeed(this, { true }, { date }) {
            if (++attempts == 1) error("离线")
            songs("联网")
        }
        assertTrue(feed.load().await().isFailure)
        feed.retryOnNextVisit()
        assertEquals(1, attempts)
        assertEquals(songs("联网"), feed.load().await().getOrThrow())

        val queued = mutableListOf<VisibleRead>()
        val reads = ReconnectReads(this, { true }) { queued.add(it) }
        reads.observe(false)
        runCatching { reads.read(VisibleRead.DESCRIPTION) { fail() } }
        runCatching { reads.read(VisibleRead.SIMILAR) { fail() } }
        reads.observe(true)
        reads.read(VisibleRead.DESCRIPTION) { Unit }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(VisibleRead.SIMILAR), queued)
    }

    @Test fun rotationWithAHealthyNetworkDoesNotRetryEarlierFailures() = runBlocking {
        val queued = mutableListOf<VisibleRead>()
        val reads = ReconnectReads(this, { true }) { queued.add(it) }
        reads.observe(true)
        runCatching { reads.read(VisibleRead.ISSUES) { throw IllegalStateException("连接超时", ApiException.Timeout()) } }
        reads.stop()
        reads.observe(true)
        coroutineContext.job.children.toList().joinAll()
        assertTrue(queued.isEmpty())
        reads.observe(false)
        reads.observe(true)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(VisibleRead.ISSUES), queued)
    }

    @Test fun lateFailureAfterRecoveryIsRetriedOnce() = runBlocking {
        val queued = mutableListOf<VisibleRead>()
        val reads = ReconnectReads(this, { true }) { queued.add(it) }
        reads.observe(true)
        runCatching {
            reads.read(VisibleRead.TRACKS) {
                reads.observe(false)
                reads.observe(true)
                throw IllegalStateException("网络超时", ApiException.Timeout())
            }
        }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(VisibleRead.TRACKS), queued)
    }

    @Test fun backgroundingDuringReconnectDefersDispatchUntilVisibleAgain() = runBlocking {
        val queued = mutableListOf<VisibleRead>()
        val reads = ReconnectReads(this, { true }) { queued.add(it) }
        reads.observe(false)
        runCatching { reads.read(VisibleRead.CHARTS) { fail() } }
        reads.observe(true)
        reads.stop()
        coroutineContext.job.children.toList().joinAll()
        assertTrue(queued.isEmpty())
        reads.observe(true)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(VisibleRead.CHARTS), queued)
    }
}
