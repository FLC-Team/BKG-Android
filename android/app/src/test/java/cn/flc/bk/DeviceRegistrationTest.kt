package cn.flc.bk

import java.io.IOException
import javax.crypto.KeyGenerator
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.ApiException
import uniffi.bk_core.QrCode
import uniffi.bk_core.QrResult

class DeviceRegistrationTest {
    private fun sample() = byteArrayOf(71, 1, 8, 34)

    private fun CoroutineScope.registration(
        read: () -> ByteArray? = { null },
        save: (ByteArray) -> Unit = {},
        apply: (ByteArray) -> Unit = {},
        request: suspend () -> ByteArray = { error("Unexpected registration") }
    ) = DeviceRegistration(this, read, save, apply, request = request).also { it.restore() }

    private suspend fun DeviceRegistration.await(expected: RegistrationStatus) {
        withTimeout(3000) {
            val actual = state.first { !it.busy }
            assertEquals(expected, actual)
        }
    }

    @Test fun authenticatedPurposeAndKeyAreSeparateFromAccount() {
        val generator = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = generator.generateKey()
        val data = sealSession(sample(), key, RecordPurpose.INSTALLATION)
        assertArrayEquals(sample(), openSession(data, key, RecordPurpose.INSTALLATION))
        assertThrows(java.security.GeneralSecurityException::class.java) { openSession(data, key) }
        assertThrows(java.security.GeneralSecurityException::class.java) {
            openSession(data, generator.generateKey(), RecordPurpose.INSTALLATION)
        }
        val legacy = sealSession(sample(), key)
        assertArrayEquals(sample(), openSession(legacy, key, RecordPurpose.LOGIN))
        assertThrows(java.security.GeneralSecurityException::class.java) {
            openSession(legacy, key, RecordPurpose.INSTALLATION)
        }
    }

    @Test fun aNewInstallationNeverRegistersOnStartOrInAnAccount() = runBlocking {
        var sent = 0
        val device = registration { sent++; sample() }
        device.submit(RegistrationStatus.NEW) { false }
        device.submit(RegistrationStatus.READ_FAILED) { true }
        device.restore()
        yield()
        device.await(RegistrationStatus.NEW)
        assertEquals(0, sent)
    }

    @Test fun concurrentTapsAndScanCannotRaceTheOnlyCommit() = runBlocking {
        val response = CompletableDeferred<ByteArray>()
        val actions = mutableListOf<String>()
        val received = sample()
        var active: ByteArray? = null
        val device = registration(
            save = { actions.add("save"); assertArrayEquals(sample(), it) },
            apply = { actions.add("apply"); active = it; assertArrayEquals(sample(), it) }
        ) { actions.add("request"); response.await() }
        repeat(5) { device.submit(RegistrationStatus.NEW) { true } }
        yield()
        assertEquals(listOf("request"), actions)
        assertFalse(device.openLogin(Any()))
        response.complete(received)
        device.await(RegistrationStatus.READY)
        device.submit(RegistrationStatus.NEW) { true }
        assertEquals(listOf("request", "save", "apply"), actions)
        assertArrayEquals(ByteArray(4), received)
        assertArrayEquals(ByteArray(4), active)
        assertTrue(device.openLogin(Any()))
    }

    @Test fun damagedRegistrationNeverBecomesAnAutomaticNewDevice() = runBlocking {
        var reads = 0
        var active = 0
        val device = registration(read = {
            when (++reads) {
                1 -> throw IOException("fixture")
                2 -> ByteArray(DEVICE_RECORD_LIMIT + 1)
                else -> sample()
            }
        }, apply = { active++ })
        device.await(RegistrationStatus.READ_FAILED)
        device.submit(RegistrationStatus.NEW) { true }
        device.submit(RegistrationStatus.READ_FAILED) { true }
        device.await(RegistrationStatus.READ_FAILED)
        assertEquals(0, active)
        device.submit(RegistrationStatus.READ_FAILED) { true }
        device.await(RegistrationStatus.READY)
        assertEquals(1, active)
        assertEquals(3, reads)
    }

    @Test fun aReceiptRetryOnlyResumesAfterSuccessfulActivation() = runBlocking {
        val actions = mutableListOf<String>()
        var reads = 0
        val device = DeviceRegistration(
            this, read = { if (++reads < 3) throw IOException("offline fixture") else sample() },
            save = { fail("Unexpected write") }, applyRecord = { actions.add("activate") },
            onRecovered = { actions.add("recover") }
        ) { error("Unexpected request") }
        device.restore()
        device.submit(RegistrationStatus.READ_FAILED) { true }
        device.await(RegistrationStatus.READ_FAILED)
        assertTrue(actions.isEmpty())
        device.submit(RegistrationStatus.READ_FAILED) { true }
        device.await(RegistrationStatus.READY)
        assertEquals(listOf("activate", "recover"), actions)
    }

    @Test fun missingFileOfAnExistingRegisteredLoginCannotTriggerFreshEnrollment() = runBlocking {
        var stored: ByteArray? = null
        val device = registration(read = { stored }) { error("Unexpected registration") }
        device.expectReceipt()
        device.submit(RegistrationStatus.NEW) { true }
        device.submit(RegistrationStatus.READ_FAILED) { true }
        device.await(RegistrationStatus.READ_FAILED)
        stored = sample()
        device.submit(RegistrationStatus.READ_FAILED) { true }
        device.await(RegistrationStatus.READY)
        device.expectReceipt()
        device.await(RegistrationStatus.READY)
    }

    @Test fun guestIsPublishedOnlyAfterBothCleanupAttempts() {
        for (file in listOf(true, false)) for (key in listOf(true, false)) for (expired in listOf(true, false)) {
            val actions = mutableListOf<String>()
            val failures = mutableListOf<Exception>()
            val message = retireLogin(
                expired, clearFile = { actions.add("file"); check(file) },
                clearKey = { actions.add("key"); check(key) }, failed = { failures.add(it) },
                publishGuest = { actions.add("guest") }
            )
            assertEquals(listOf("file", "key") + if (expired || file || key) listOf("guest") else emptyList(), actions)
            assertEquals(listOf(file, key).count { !it }, failures.size)
            assertEquals(file && key && !expired, message == null)
        }
    }

    @Test fun localRetryReusesResponseAndRestoresWithoutSendingOnNextStart() = runBlocking {
        var sent = 0
        var writes = 0
        var persisted: ByteArray? = null
        var loaded = 0
        val device = registration(
            save = { if (++writes == 1) throw IOException("full"); persisted = it.copyOf() },
            apply = { assertArrayEquals(sample(), it); loaded++ }
        ) { sent++; sample() }
        device.submit(RegistrationStatus.NEW) { true }
        device.await(RegistrationStatus.SAVE_FAILED)
        assertEquals(0, loaded)
        device.submit(RegistrationStatus.SAVE_FAILED) { true }
        device.await(RegistrationStatus.READY)
        assertEquals(2, writes)
        val reboot = registration(read = { persisted?.copyOf() }, apply = {
            assertArrayEquals(sample(), it)
            loaded++
        }) { sent++; sample() }
        reboot.await(RegistrationStatus.READY)
        assertEquals(2, loaded)
        assertEquals(1, sent)
    }

    @Test fun afterWriteOnlyReadTheDurableReceiptOnActivationFailure() = runBlocking {
        var attempts = 0
        var sent = 0
        var writes = 0
        val device = registration(
            read = { if (writes == 0) null else sample() },
            save = { writes++ },
            apply = { if (attempts++ == 0) throw ApiException.InvalidInput() }
        ) { sent++; sample() }
        device.submit(RegistrationStatus.NEW) { true }
        device.await(RegistrationStatus.READ_FAILED)
        device.submit(RegistrationStatus.READ_FAILED) { true }
        device.await(RegistrationStatus.READY)
        assertEquals(1, sent)
        assertEquals(1, writes)
        assertEquals(2, attempts)
    }

    @Test fun anUncertainOrRejectedRequestDoesNotWriteOrRetry() = runBlocking {
        val outcomes = listOf(
            ApiException.Denied() to RegistrationStatus.DENIED,
            ApiException.WriteRejected() to RegistrationStatus.BUSY,
            ApiException.InvalidInput() to RegistrationStatus.UNAVAILABLE,
            ApiException.Challenge() to RegistrationStatus.VERIFY,
            ApiException.RateLimited() to RegistrationStatus.LIMITED,
            ApiException.Network() to RegistrationStatus.UNKNOWN,
            ApiException.Timeout() to RegistrationStatus.UNKNOWN,
            ApiException.WriteUnknown() to RegistrationStatus.UNKNOWN,
            ApiException.InvalidResponse() to RegistrationStatus.UNKNOWN,
            ApiException.Unconfigured() to RegistrationStatus.UNAVAILABLE
        )
        for ((error, expected) in outcomes) {
            var attempts = 0
            val device = registration(save = { fail("Unexpected write") }) { attempts++; throw error }
            device.submit(RegistrationStatus.NEW) { true }
            device.await(expected)
            device.submit(RegistrationStatus.NEW) { true }
            yield()
            assertEquals(1, attempts)
        }
    }

    @Test fun anOldWindowCannotReleaseAnotherOneOrStartARequest() = runBlocking {
        var calls = 0
        val device = registration { calls++; sample() }
        val first = Any()
        val second = Any()
        assertTrue(device.openLogin(first))
        assertTrue(device.openLogin(first))
        assertFalse(device.openLogin(second))
        device.closeLogin(first)
        assertTrue(device.openLogin(second))
        device.closeLogin(first)
        assertTrue(device.loginOpen.value)
        device.submit(RegistrationStatus.NEW) { true }
        yield()
        assertEquals(0, calls)
        device.closeLogin(second)
        assertFalse(device.loginOpen.value)
    }

    @Test fun loginLocksCoverIdleQrAndPollingAndReleaseOnDismissSuccessAndCleanup() = runBlocking {
        val device = registration()
        var accepted = 0
        val scan = LoginScan(
            this, { QrCode("test", "sample") }, { QrResult(4, sample()) },
            { accepted++ }, { 0L }, wait = {}, registration = device
        )
        scan.start()
        assertTrue(device.loginOpen.value)
        device.submit(RegistrationStatus.NEW) { true }
        scan.dismiss()
        assertFalse(device.loginOpen.value)
        scan.start()
        scan.visible(true)
        yield()
        assertEquals(1, accepted)
        assertFalse(device.loginOpen.value)
        scan.start()
        assertTrue(device.loginOpen.value)
        scan.dispose()
        assertFalse(device.loginOpen.value)
        device.await(RegistrationStatus.NEW)
    }

    @Test fun failedCommitCannotBeReadBackAsADurableInstallation() {
        var visible: String? = null
        var reads = 0
        val device = InstallationId({ reads++; visible }) {
            visible = it
            false
        }
        assertThrows(IllegalStateException::class.java) { device.get() }
        assertNotNull(visible)
        assertThrows(IllegalStateException::class.java) { device.get() }
        assertEquals(1, reads)
        for (bad in listOf("", "0-0-0-0-1", "00000000-0000-0000-0000-000000000000")) {
            val damaged = InstallationId({ bad }) { fail("Existing identity replaced"); false }
            assertThrows(IllegalStateException::class.java) { damaged.get() }
        }
    }

    @Test fun stableUuidIsWrittenOnceAndNeverRegeneratedOnUpgrade() {
        var persisted: String? = null
        var saves = 0
        fun install() = InstallationId({ persisted }) { persisted = it; saves++; true }
        val id = install().get()
        assertEquals(id, persisted)
        assertEquals(id, install().get())
        assertEquals(1, saves)
    }

    @Test fun unavailableIdentityDoesNotReadOrRequestARegistration() = runBlocking {
        val device = DeviceRegistration(this, { error("Read with no identity") }, {}, {}) { error("Unexpected request") }
        device.restore(identityAvailable = false)
        device.submit(RegistrationStatus.NEW) { true }
        device.await(RegistrationStatus.LOCAL_FAILURE)
    }

    @Test fun retriesAreExplicitAndBoundedButLocalRejectionDoesNotSpendNetworkBudget() = runBlocking {
        var instant = 500L
        var calls = 0
        val device = DeviceRegistration(this, { null }, {}, {}, { instant }) {
            if (++calls == 1) throw ApiException.WriteRejected()
            throw ApiException.Timeout()
        }
        device.restore()
        device.submit(RegistrationStatus.NEW) { true }
        device.await(RegistrationStatus.BUSY)
        assertEquals(0L, device.waitMillis())
        repeat(3) { count ->
            device.submit(device.state.value) { true }
            device.await(RegistrationStatus.UNKNOWN)
            assertEquals(count + 2, calls)
            if (count < 2) {
                instant += 299_999
                assertEquals(1L, device.waitMillis())
                device.submit(RegistrationStatus.UNKNOWN) { true }
                yield()
                assertEquals(count + 2, calls)
                instant++
                assertEquals(0L, device.waitMillis())
            }
        }
        instant += 600_000
        assertEquals(-1L, device.waitMillis())
        device.submit(RegistrationStatus.UNKNOWN) { true }
        yield()
        assertEquals(4, calls)
    }

    @Test fun oldScanCannotReacquireOwnershipAfterDisposal() = runBlocking {
        val registry = registration { sample() }
        val old = CoroutineScope(Job())
        val scan = LoginScan(old, { error("Unexpected challenge") }, { error("Unexpected poll") }, {},
            { 0 }, registration = registry)
        scan.start()
        assertTrue(registry.loginOpen.value)
        old.cancel()
        scan.dispose()
        scan.start()
        assertFalse(registry.loginOpen.value)
        registry.submit(RegistrationStatus.NEW) { true }
        registry.await(RegistrationStatus.READY)
    }

    @Test fun sessionChangeDuringDispatchDiscardsResult() = runBlocking {
        val reply = sample()
        var current = true
        val device = registration(save = { fail("Stale session") }) {
            current = false
            reply
        }
        device.submit(RegistrationStatus.NEW) { current }
        device.await(RegistrationStatus.UNKNOWN)
        assertArrayEquals(ByteArray(reply.size), reply)
    }
}
