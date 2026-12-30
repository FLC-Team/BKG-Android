package cn.flc.bk

import javax.crypto.KeyGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class AccountTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun sessionEnvelopeRoundTripsOpaqueBytesWithFreshProviderIvs() {
        val synthetic = ByteArray(256) { it.toByte() }
        val first = sealSession(synthetic, key)
        val second = sealSession(synthetic, key)
        assertFalse(first.contentEquals(second))
        assertArrayEquals(synthetic, openSession(first, key))
        assertArrayEquals(synthetic, openSession(second, key))
    }

    @Test fun missingOrUnsupportedRecordsDoNotRestore() {
        assertThrows(IllegalArgumentException::class.java) { sealSession(ByteArray(0), key) }
        assertThrows(IllegalArgumentException::class.java) { openSession(ByteArray(0), key) }
        assertThrows(IllegalArgumentException::class.java) { openSession(ByteArray(128), key) }
    }
}
