package cn.flc.bk

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.ApiException

class MobileLoginTest {
    private val phone = "13" + "0".repeat(9)
    private val code = "001235"

    private fun CoroutineScope.form(
        send: suspend (String) -> Unit = { error("unexpected send") },
        verify: suspend (String, String) -> ByteArray = { _, _ -> error("unexpected verification") },
        accept: suspend (ByteArray) -> Unit = { error("unexpected save") },
        now: () -> Long = { 0L },
        current: () -> Boolean = { true },
        device: DeviceRegistration? = null,
        prepare: suspend () -> Unit = {}
    ) = MobileLogin(this, send, verify, accept, now, current, device, prepare)

    private fun MobileLogin.fill() {
        start()
        visible(true)
        editPhone(phone)
        editCode(code)
    }

    @Test fun noAutomaticRequestAndNoSecretInUiDiagnostics() = runBlocking {
        var sends = 0
        val screen = form(send = { sends++ })
        screen.start()
        for (bad in listOf("1234", "11" + "0".repeat(9), "+86", "１３")) {
            screen.editPhone(bad)
            assertFalse(screen.state.value!!.validPhone)
        }
        screen.editPhone(phone)
        screen.editCode("1234567")
        screen.editCode("123a")
        assertFalse(screen.state.value!!.canSignIn)
        screen.editCode(code)
        val draft = screen.state.value!!
        assertTrue(draft.canSignIn)
        assertFalse(draft.toString().contains(phone) || draft.toString().contains(code))
        screen.sendCode()
        screen.signIn()
        screen.visible(true)
        yield()
        assertEquals(0, sends)
        screen.editPhone(phone.dropLast(1))
        assertTrue(screen.state.value!!.code.isEmpty())
        screen.dismiss()
        screen.start()
        assertEquals("", screen.state.value!!.phone)
        screen.dispose()
    }

    @Test fun onePressOneSendSixtySecondsAndNoReplayAfterRecreation() = runBlocking {
        var clock = 5L
        var sends = 0
        val screen = form(send = { assertEquals(phone, it); sends++ }, now = { clock })
        screen.fill()
        screen.sendCode()
        screen.sendCode()
        assertFalse(screen.state.value!!.editable)
        yield()
        assertEquals(1, sends)
        assertEquals(60, screen.remainingSeconds())
        assertEquals("", screen.state.value!!.code)
        screen.dismiss()
        screen.fill()
        screen.sendCode()
        screen.visible(false)
        clock += 59999
        screen.visible(true)
        assertEquals(1, screen.remainingSeconds())
        screen.sendCode()
        clock++
        yield()
        assertEquals(1, sends)
        screen.sendCode()
        yield()
        assertEquals(2, sends)
        screen.dismiss()
    }

    @Test fun sendingFailureDistinguishesDefiniteRefusalFromUncertainDelivery() = runBlocking {
        for (reason in listOf(ApiException.Timeout(), ApiException.Network(), ApiException.Challenge(), ApiException.Denied())) {
            val screen = form(send = { throw reason })
            screen.fill()
            screen.sendCode()
            yield()
            assertEquals(if (reason is ApiException.Timeout || reason is ApiException.Network) 60 else 0,
                screen.remainingSeconds())
            assertTrue(screen.state.value!!.editable)
            screen.dismiss()
        }
    }

    @Test fun aPauseDuringClientSetupRetiresBothKindsOfUnsentActionEvenAfterFastResume() = runBlocking {
        for (sending in listOf(true, false)) {
            val ready = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            var requests = 0
            val login = form(send = { requests++ }, verify = { _, _ -> requests++; byteArrayOf(1) },
                prepare = {
                    withContext(NonCancellable) {
                        ready.await()
                        finished.complete(Unit)
                    }
                })
            login.fill()
            if (sending) login.sendCode() else login.signIn()
            yield()
            login.visible(false)
            login.visible(true)
            ready.complete(Unit)
            withTimeout(2000) { finished.await() }
            assertEquals(0, requests)
            assertEquals(0, login.remainingSeconds())
            val prompt = checkNotNull(login.state.value)
            assertTrue(prompt.editable)
            assertEquals("", prompt.code)
            assertTrue(prompt.message.contains("未发出"))
            login.dispose()
        }
    }

    @Test fun clientSetupChecksTheOriginalWindowAndLoginBeforeSending() = runBlocking {
        for (switching in listOf(true, false)) {
            val ready = CompletableDeferred<Unit>()
            var active = true
            var requests = 0
            val login = form(send = { requests++ }, current = { active },
                prepare = { withContext(NonCancellable) { ready.await() } })
            login.fill()
            login.sendCode()
            yield()
            if (switching) active = false else {
                login.dismiss()
                login.fill()
            }
            ready.complete(Unit)
            yield()
            assertEquals(0, requests)
            assertEquals(0, login.remainingSeconds())
            if (switching) assertNull(login.state.value)
            else assertEquals(code, login.state.value!!.code)
            login.dispose()
        }
    }

    @Test fun failedSetupCanRetryButAStartedSendKeepsItsCooldownAcrossDismissal() = runBlocking {
        var attempts = 0
        var sends = 0
        var clock = 10L
        val sent = CompletableDeferred<Unit>()
        val login = form(now = { clock }, prepare = {
            if (++attempts == 1) throw UnsatisfiedLinkError(phone)
            clock += 30_000L
        }, send = { sends++; sent.await() })
        login.fill()
        login.sendCode()
        yield()
        assertEquals(0, sends)
        assertEquals(0, login.remainingSeconds())
        assertFalse(login.state.value!!.message.contains(phone))
        login.sendCode()
        yield()
        assertEquals(1, sends)
        assertEquals(60, login.remainingSeconds())
        login.visible(false)
        login.dismiss()
        sent.complete(Unit)
        login.fill()
        login.sendCode()
        yield()
        assertEquals(1, sends)
        assertEquals(60, login.remainingSeconds())
        login.dispose()
    }

    @Test fun oldSendCannotKeepAWindowOpenAfterSwitchingAccounts() = runBlocking {
        for (fails in listOf(true, false)) {
            var current = true
            val login = form(send = {
                current = false
                if (fails) throw ApiException.Network()
            }, current = { current })
            login.fill()
            login.sendCode()
            yield()
            assertNull(login.state.value)
            login.dispose()
        }
    }

    @Test fun successfulLoginWaitsForAnActiveWindowAndErasesReturnedBytes() = runBlocking {
        val secret = byteArrayOf(3, 6)
        val sent = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        var submissions = 0
        var saves = 0
        val screen = form(verify = { number, otp ->
            assertEquals(phone, number)
            assertEquals(code, otp)
            submissions++
            sent.complete(Unit)
            reply.await()
            secret
        }, accept = { saves++; assertTrue(it.contentEquals(byteArrayOf(3,6))) })
        screen.fill()
        screen.signIn()
        screen.signIn()
        withTimeout(2000) { sent.await() }
        screen.visible(false)
        reply.complete(Unit)
        yield()
        assertEquals(0, saves)
        assertEquals(1, submissions)
        assertEquals("", screen.state.value!!.code)
        screen.visible(true)
        withTimeout(2000) { screen.state.first { it == null } }
        assertEquals(1, saves)
        assertArrayEquals(ByteArray(2), secret)
    }

    @Test fun suspendedConfirmationCountsDeepSleepFromReceiptAndExpiresAtTheBoundary() = runBlocking {
        for (elapsed in listOf(59_999L, 60_000L, 60_001L)) {
            var clock = 100L
            var submissions = 0
            var saves = 0
            val reply = byteArrayOf(8)
            val sent = CompletableDeferred<Unit>()
            val received = CompletableDeferred<Unit>()
            val screen = form(verify = { _, _ ->
                submissions++
                sent.complete(Unit)
                received.await()
                clock += 10_000L // Network time is outside the confirmation window.
                reply
            }, accept = { saves++ }, now = { clock })
            screen.fill()
            screen.signIn()
            withTimeout(2000) { sent.await() }
            screen.visible(false)
            received.complete(Unit)
            yield()
            assertEquals(1, submissions)
            assertEquals(0, saves)
            assertEquals(MobileStep.CHECKING, screen.state.value!!.step)
            // Advance elapsedRealtime without firing the coroutine's delayed timeout.
            clock += elapsed
            screen.visible(true)
            withTimeout(2000) { while (reply[0].toInt() != 0) yield() }
            if (elapsed < 60_000L) {
                assertEquals(1, saves)
                assertNull(screen.state.value)
            } else {
                assertEquals(0, saves)
                val prompt = checkNotNull(screen.state.value)
                assertTrue(prompt.editable)
                assertEquals("登录确认超时，请重新登录", prompt.message)
                assertTrue(prompt.phone.isEmpty() && prompt.code.isEmpty())
                screen.signIn()
                yield()
                assertEquals(1, submissions)
            }
            screen.dispose()
        }
    }

    @Test fun leavingWhileTheReplyWaitsCannotSaveOrReplaceAReopenedForm() = runBlocking {
        for (action in listOf("dismiss", "dispose", "switch")) {
            var clock = 10L
            var current = true
            var saves = 0
            val reply = byteArrayOf(7)
            val sent = CompletableDeferred<Unit>()
            val received = CompletableDeferred<Unit>()
            val screen = form(verify = { _, _ -> sent.complete(Unit); received.await(); reply }, accept = { saves++ },
                now = { clock }, current = { current })
            screen.fill()
            screen.signIn()
            withTimeout(2000) { sent.await() }
            screen.visible(false)
            received.complete(Unit)
            yield()
            assertEquals(MobileStep.CHECKING, screen.state.value!!.step)
            when (action) {
                "dismiss" -> { screen.dismiss(); screen.start() }
                "dispose" -> screen.dispose()
                "switch" -> current = false
            }
            val reopened = screen.state.value
            clock += 60_000L
            screen.visible(true)
            withTimeout(2000) { while (reply[0].toInt() != 0) yield() }
            assertEquals(0, saves)
            if (action == "dismiss") {
                val draft = checkNotNull(reopened)
                assertSame(draft, screen.state.value)
                assertTrue(draft.message.isEmpty())
            } else assertNull(screen.state.value)
            screen.dispose()
        }
    }

    @Test fun cancelledOrSwitchedAccountCannotConsumeAnEarlierReply() = runBlocking {
        for (cancelled in listOf(true, false)) {
            var active = true
            val response = CompletableDeferred<Unit>()
            val secret = byteArrayOf(8)
            var saved = false
            val screen = form(verify = { _, _ ->
                withContext(NonCancellable) { response.await(); secret }
            }, current = { active }, accept = { saved = true })
            screen.fill()
            screen.signIn()
            yield()
            if (cancelled) {
                screen.dismiss()
                screen.start()
            } else active = false
            response.complete(Unit)
            withTimeout(2000) { while (secret[0].toInt() != 0) yield() }
            assertFalse(saved)
            if (cancelled) assertEquals("", screen.state.value!!.phone)
            screen.dispose()
        }
    }

    @Test fun failedSaveNeverResubmitsAndNeverDisplaysAnExceptionOrOldCode() = runBlocking {
        var verifies = 0
        val bytes = byteArrayOf(7)
        val login = form(verify = { _, _ -> verifies++; bytes }, accept = { error(phone) })
        login.fill()
        login.signIn()
        yield()
        assertEquals("无法安全保存登录信息，未切换账号", login.state.value!!.message)
        assertArrayEquals(ByteArray(1), bytes)
        login.signIn()
        yield()
        assertEquals(1, verifies)
        login.dispose()
        val reasons = listOf(ApiException.CodeExpired(), ApiException.CodeInvalid(), ApiException.MultipleAccounts(),
            ApiException.Challenge(), ApiException.RateLimited(), ApiException.Timeout(), IllegalStateException(phone))
        val labels = reasons.map { mobileError(it, MobileStep.CHECKING) }
        assertEquals(reasons.size, labels.toSet().size)
        assertTrue(labels.none { phone in it })
    }

    @Test fun registrationQrAndSmsCannotCompeteForTheSameDeviceIdentity() = runBlocking {
        var requests = 0
        val device = DeviceRegistration(this, { null }, {}, {}, request = { requests++; byteArrayOf(1) })
        device.restore()
        val first = form(device = device)
        val other = Any()
        first.start()
        assertTrue(device.loginOpen.value)
        assertFalse(device.openLogin(other))
        device.submit(RegistrationStatus.NEW) { true }
        yield()
        assertEquals(0, requests)
        first.dispose()
        assertTrue(device.openLogin(other))
        val second = form(device = device)
        second.start()
        assertNull(second.state.value)
        device.closeLogin(other)
        second.start()
        assertNotNull(second.state.value)
        second.dismiss()
        assertFalse(device.loginOpen.value)
    }
}
