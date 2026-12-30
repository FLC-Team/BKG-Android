package cn.flc.bk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.ApiException
import uniffi.bk_core.QrCode
import uniffi.bk_core.QrResult

class LoginScanTest {
    private fun CoroutineScope.scan(
        request: suspend () -> QrCode = { QrCode("sample", "display") },
        accept: suspend (ByteArray) -> Unit = { fail("unexpected login") },
        now: () -> Long = { 0L },
        wait: suspend (Long) -> Unit = {},
        poll: suspend (String) -> QrResult
    ) = LoginScan(this, request, poll, accept, now, wait)

    @Test fun handoffAcceptsOnlyTheExactFirstPartyPageForTheCurrentKey() {
        val page = "https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode="
        val key = "demo_2-AB"
        val link = requireNotNull(kugouLoginLink(QrCode(key, page + key)))
        assertTrue(link.startsWith("kugou://start.weixin?"))
        val payload = org.json.JSONObject(link.substringAfter('?'))
        assertEquals("303", payload.getString("cmd"))
        assertEquals(9, payload.getInt("type"))
        assertEquals(page + key, payload.getJSONObject("jsonStr").getString("url"))
        for (bad in listOf("", "0", "Null", "undefined", "k&x", "a/b", "a#b", "a%20b", "x".repeat(513))) {
            assertNull(kugouLoginLink(QrCode(bad, page + bad)))
        }
        for (bad in listOf(page + "stale", page + key + "&next=x", page.replace("h5.", "other.") + key)) {
            assertNull(kugouLoginLink(QrCode(key, bad)))
        }
    }

    @Test fun returningToTheSameCodeWaitsForActualConfirmationAndNeverReopens() = runBlocking {
        val ticks = Channel<Unit>(Channel.UNLIMITED)
        var clock = 0L
        var requests = 0
        var launches = 0
        var polls = 0
        var saves = 0
        val bytes = byteArrayOf(8)
        val scan = scan(request = { requests++; QrCode("first", "display") },
            wait = { ticks.receive() }, now = { clock }, accept = { saves++ }) { key ->
            assertEquals("first", key)
            when (++polls) {
                1 -> QrResult(1, byteArrayOf())
                2 -> QrResult(2, byteArrayOf())
                else -> QrResult(4, bytes)
            }
        }
        scan.start()
        scan.visible(true)
        yield()
        val challenge = scan.state.value!!.challenge!!
        fun tap() = scan.openKugou(challenge) { launches++; KugouLaunch.SENT }
        tap()
        tap()
        assertEquals(1, launches)
        scan.visible(false)
        clock = 60_000L
        tap()
        ticks.send(Unit)
        yield()
        assertEquals(0, polls)
        scan.visible(true)
        yield()
        assertSame(challenge, scan.state.value!!.challenge)
        assertEquals(KugouLaunch.SENT.hint, scan.state.value!!.message)
        assertEquals(0, saves)
        ticks.send(Unit)
        yield()
        assertNull(scan.state.value!!.challenge)
        tap()
        ticks.send(Unit)
        yield()
        assertEquals(1, saves)
        assertArrayEquals(byteArrayOf(0), bytes)
        assertNull(scan.state.value)
        tap()
        assertEquals(1, launches)
        assertEquals(1, requests)
    }

    @Test fun failedLaunchKeepsQrAndOldGesturesCannotLaunchExpiredOrReplacementCodes() = runBlocking {
        val ticks = Channel<Unit>(Channel.UNLIMITED)
        var clock = 0L
        var launches = 0
        val scan = scan(wait = { if (it == 2_000L) ticks.receive() }, now = { clock }) {
            QrResult(1, byteArrayOf())
        }
        scan.start()
        scan.visible(true)
        yield()
        val old = scan.state.value!!.challenge!!
        fun tap(target: ScanChallenge) = scan.openKugou(target) { launches++; KugouLaunch.UNAVAILABLE }
        tap(old)
        ticks.send(Unit)
        yield()
        assertEquals("display", scan.state.value!!.url)
        assertEquals(KugouLaunch.UNAVAILABLE.hint, scan.state.value!!.message)
        clock = 300_000L
        tap(old)
        ticks.send(Unit)
        yield()
        val fresh = scan.state.value!!.challenge!!
        assertNotSame(old, fresh)
        tap(old)
        assertEquals(1, launches)
        tap(fresh)
        assertEquals(2, launches)
        scan.dismiss()
        clock += 5_000L
        tap(fresh)
        assertEquals(2, launches)
    }

    @Test fun waitsForVisibleDialogAndResumesWithoutCreatingAnotherCode() = runBlocking {
        var requests = 0
        var polls = 0
        var saved = 0
        val bytes = byteArrayOf(9)
        val scan = scan(
            request = { requests++; QrCode("sample", "display") },
            accept = { saved = it.single().toInt() }
        ) { polls++; QrResult(4, bytes) }
        scan.start()
        scan.start()
        yield()
        assertEquals(0, requests)
        scan.visible(true)
        yield()
        assertEquals(1, requests)
        assertEquals(1, polls)
        assertEquals(9, saved)
        assertArrayEquals(byteArrayOf(0), bytes)
        assertNull(scan.state.value)
    }

    @Test fun hiddenConfirmationWaitsThenTimesOutInsteadOfLoggingIn() = runBlocking {
        var clock = 0L
        var requests = 0
        val bytes = byteArrayOf(7)
        lateinit var scan: LoginScan
        scan = scan(request = { requests++; QrCode("sample", "display") }, now = { clock }) {
            if (requests == 1) {
                scan.visible(false)
                QrResult(4, bytes)
            } else QrResult(0, byteArrayOf())
        }
        scan.start()
        scan.visible(true)
        yield()
        assertEquals(1, requests)
        clock = 300_000
        scan.visible(true)
        yield()
        assertArrayEquals(byteArrayOf(0), bytes)
        assertEquals(2, requests)
        assertTrue(scan.state.value!!.retry)
    }

    @Test fun dismissalAndReopeningCannotCommitAnEarlierResult() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        val stale = byteArrayOf(2)
        var calls = 0
        val scan = scan {
            if (++calls == 1) withContext(NonCancellable) {
                pending.await()
                QrResult(4, stale)
            } else throw ApiException.Challenge()
        }
        scan.start()
        scan.visible(true)
        yield()
        scan.dismiss()
        scan.start()
        scan.visible(true)
        yield()
        pending.complete(Unit)
        withTimeout(2_000) { while (stale[0].toInt() != 0) yield() }
        assertEquals("需要先在酷狗完成设备验证", scan.state.value!!.message)
    }

    @Test fun aPassiveWaitHasOneBoundedRenewalAndNoOverlappingPolls() = runBlocking {
        var polls = 0
        var requests = 0
        var renewals = 0
        val scan = scan(
            request = { requests++; QrCode("sample", "display") },
            wait = { if (it == 1_000L) renewals++ else assertEquals(2_000L, it) }
        ) { polls++; QrResult(1, byteArrayOf()) }
        scan.start()
        scan.visible(true)
        yield()
        assertEquals(300, polls)
        assertEquals(2, requests)
        assertEquals(1, renewals)
        assertNull(scan.state.value!!.url)
        assertTrue(scan.state.value!!.retry)
    }

    @Test fun scannedHidesImageAndTransientFailuresKeepTheSameCode() = runBlocking {
        var polls = 0
        val saved = mutableListOf<Int>()
        lateinit var scan: LoginScan
        scan = scan(accept = { saved.add(it.single().toInt()) }) {
            assertEquals("sample", it)
            when (++polls) {
                1 -> throw ApiException.Network()
                2 -> QrResult(2, byteArrayOf())
                3 -> {
                    assertNull(scan.state.value!!.url)
                    throw ApiException.Timeout()
                }
                4 -> throw ApiException.Timeout()
                else -> {
                    assertNull(scan.state.value!!.url)
                    QrResult(4, byteArrayOf(3))
                }
            }
        }
        scan.start()
        scan.visible(true)
        yield()
        assertEquals(5, polls)
        assertEquals(listOf(3), saved)
    }

    @Test fun rateLimitAndMissingCredentialsNeverRetryOrSaveAutomatically() = runBlocking {
        var calls = 0
        val scan = scan {
            when (++calls) {
                1 -> throw ApiException.RateLimited()
                2 -> QrResult(4, byteArrayOf())
                else -> throw ApiException.Timeout()
            }
        }
        scan.start()
        scan.visible(true)
        yield()
        assertEquals(1, calls)
        assertTrue(scan.state.value!!.message.contains("频繁"))
        scan.start()
        yield()
        assertEquals(2, calls)
        assertTrue(scan.state.value!!.retry)
        scan.start()
        yield()
        assertEquals(5, calls)
        assertTrue(scan.state.value!!.message.contains("超时"))
    }

    @Test fun networkFailureAfterDeadlineCannotRedisplayTheExpiredCode() = runBlocking {
        var clock = 0L
        var requests = 0
        var polls = 0
        val scan = scan(request = { requests++; QrCode("sample", "display") }, now = { clock }) {
            if (++polls == 3) clock = 300_001L
            if (requests == 1) throw ApiException.Timeout()
            QrResult(0, byteArrayOf())
        }
        scan.start()
        scan.visible(true)
        yield()
        assertEquals(2, requests)
        assertEquals(4, polls)
        assertNull(scan.state.value!!.url)
        assertEquals("二维码已过期", scan.state.value!!.message)
    }

    @Test fun failedCommitClearsBytesAndRenderFailureInvalidatesCurrentPoll() = runBlocking {
        val bytes = byteArrayOf(4)
        var polls = 0
        val save = scan(accept = { throw java.io.IOException("synthetic") }) { QrResult(4, bytes) }
        save.start()
        save.visible(true)
        yield()
        assertTrue(save.state.value!!.message.contains("安全保存"))
        assertArrayEquals(byteArrayOf(0), bytes)
        lateinit var scan: LoginScan
        scan = scan(wait = { scan.renderFailed("display") }) { polls++; QrResult(1, byteArrayOf()) }
        scan.start()
        scan.visible(true)
        yield()
        assertEquals(0, polls)
        assertTrue(scan.state.value!!.message.contains("无法显示"))
    }
}
