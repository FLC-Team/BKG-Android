package cn.flc.bk

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException
import uniffi.bk_core.BkClient

/** Only isolated clients, synthetic bytes and a test key. Never invoke registerDevice or
 * install a fixture in the application's real client, settings or account vault.
 */
@RunWith(AndroidJUnit4::class)
class RegistrationDeviceTest {
    private val installation = "00000000-0000-4000-8000-000000000001"

    // Mirror the fixture in core/src/registration.rs. No live registration identifiers.
    private fun receipt(): ByteArray = "BKD".toByteArray() + byteArrayOf(1) +
        "459c7999f440244b163b38e375fededd".toByteArray() + byteArrayOf(6) + "sample".toByteArray()

    private fun isolated(action: (File, RegistrationFile) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "registration-test-").toFile()
        val alias = "cn.flc.bk.fixture." + UUID.randomUUID()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val records = RegistrationFile(root) { create ->
                val found = store.getKey(alias, null) as? SecretKey
                found ?: run {
                    check(create)
                    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                    generator.init(
                        KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build()
                    )
                    generator.generateKey()
                }
            }
            action(root, records)
        } finally {
            store.deleteEntry(alias)
            root.listFiles().orEmpty().forEach { Files.deleteIfExists(it.toPath()) }
            Files.deleteIfExists(root.toPath())
        }
    }

    @Test fun installationReceiptIsAuthenticatedBeforeNativeActivationAndBoundToOneInstall() = isolated { root, file ->
        assertNull(file.read())
        var posts = 0
        val client = BkClient(installation)
        try {
            runBlocking {
                val enrollment = DeviceRegistration(this, file::read, file::save, client::useRegistration) {
                    posts++
                    receipt()
                }
                enrollment.restore()
                enrollment.submit(RegistrationStatus.NEW) { true }
                enrollment.submit(RegistrationStatus.NEW) { true }
                val status = withTimeout(5000) { enrollment.state.first { !it.busy } }
                assertEquals(RegistrationStatus.READY, status)
            }
        } finally { client.close() }

        val encrypted = root.listFiles()!!.single().readBytes()
        assertEquals(receipt().size + RECORD_OVERHEAD, encrypted.size)
        assertFalse(encrypted.toString(Charsets.ISO_8859_1).contains("sample"))
        assertArrayEquals(receipt(), file.read())
        val restart = BkClient(installation)
        val other = BkClient("00000000-0000-4000-8000-000000000002")
        try {
            runBlocking {
                val reload = DeviceRegistration(this, file::read, file::save, restart::useRegistration) {
                    posts++
                    receipt()
                }
                reload.restore()
                assertEquals(RegistrationStatus.READY, reload.state.value)
                assertEquals(1, posts)
                restart.useRegistration(receipt())
                val foreign = runCatching { other.useRegistration(receipt()) }.exceptionOrNull()
                assertTrue(foreign is ApiException.InvalidInput)
                val wrong = DeviceRegistration(this, file::read, file::save, other::useRegistration) {
                    error("no network")
                }
                wrong.restore()
                assertEquals(RegistrationStatus.READ_FAILED, wrong.state.value)
            }
        } finally {
            restart.close()
            other.close()
        }
        assertArrayEquals(encrypted, root.listFiles()!!.single().readBytes())
    }

    @Test fun aDamagedRecordCannotBeSilentlyReplacedOrMistakenForFirstRun() = isolated { root, file ->
        file.save(receipt())
        val path = root.listFiles()!!.single()
        val original = path.readBytes()
        file.save(receipt())
        assertArrayEquals(original, path.readBytes())
        assertTrue(runCatching { file.save(byteArrayOf(1)) }.isFailure)
        assertArrayEquals(original, path.readBytes())
        val damaged = original.copyOf(original.size - 1)
        path.writeBytes(damaged)
        assertTrue(runCatching { file.read() }.isFailure)
        assertTrue(runCatching { file.save(receipt()) }.isFailure)
        assertArrayEquals(damaged, path.readBytes())
        path.writeBytes(ByteArray(DEVICE_RECORD_LIMIT + RECORD_OVERHEAD + 1))
        assertTrue(runCatching { file.read() }.isFailure)
    }

    @Test fun registrationBoundLoginWaitsForAnIndependentReceipt() = isolated { _, file ->
        val fixture = """{"version":2,"mid":"180503991531586986037593552425448960952","userid":12,"token":"placeholder","dfid":"sample"}"""
        val client = BkClient(installation)
        var credentialsRead = 0
        try {
            runBlocking {
                val device = DeviceRegistration(
                    this, read = { file.read() ?: throw java.io.IOException("temporarily unavailable") },
                    save = { error("Unexpected write") }, applyRecord = client::useRegistration,
                    onRecovered = {
                        credentialsRead++
                        val account = client.withSession(fixture.toByteArray())
                        try { assertEquals("12", account.profile().userId) } finally { account.close() }
                    }
                ) { error("Unexpected request") }
                device.restore()
                assertEquals(RegistrationStatus.READ_FAILED, device.state.value)
                val failure = runCatching { client.withSession(fixture.toByteArray()) }.exceptionOrNull()
                assertTrue(failure is ApiException.SessionUnconfirmed)
                file.save(receipt())
                device.submit(RegistrationStatus.READ_FAILED) { true }
                val status = withTimeout(5000) { device.state.first { !it.busy } }
                assertEquals(RegistrationStatus.READY, status)
                assertEquals(1, credentialsRead)
            }
        } finally { client.close() }
    }
}
