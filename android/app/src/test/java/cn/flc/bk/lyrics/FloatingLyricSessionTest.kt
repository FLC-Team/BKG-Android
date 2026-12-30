package cn.flc.bk.lyrics

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class FloatingLyricSessionTest {
    @Test fun blockedReadCannotDelayReplacementOrWriteOverSameTrackAfterReturn() = runBlocking {
        var window: String? = null
        val session = FloatingLyricSession(this) { window = null }
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        session.replace { current ->
            window = "A"
            reading.complete(Unit)
            withContext(NonCancellable) {
                release.await()
                if (current()) window = "old"
                returned.complete(Unit)
            }
        }
        try {
            withTimeout(5000) { reading.await() }
            for (name in listOf("B", "A", "A revised")) {
                val started = CompletableDeferred<Unit>()
                session.replace { current ->
                    if (current()) window = name
                    started.complete(Unit)
                }
                withTimeout(5000) { started.await() }
                assertEquals(name, window)
                assertFalse(returned.isCompleted)
            }
        } finally {
            release.complete(Unit)
        }
        withTimeout(5000) { returned.await() }
        assertEquals("A revised", window)
        session.close()
    }

    @Test fun closingDetachesBeforeProviderReturnsAndNeverReopensWindow() = runBlocking {
        var window: String? = null
        val session = FloatingLyricSession(this) { window = null }
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        session.replace { current ->
            window = "A"
            reading.complete(Unit)
            withContext(NonCancellable) {
                release.await()
                if (current()) window = "late"
                returned.complete(Unit)
            }
        }
        try {
            withTimeout(5000) { reading.await() }
            session.close()
            assertNull(window)
            assertFalse(returned.isCompleted)
        } finally {
            release.complete(Unit)
        }
        withTimeout(5000) { returned.await() }
        assertNull(window)
    }
}
