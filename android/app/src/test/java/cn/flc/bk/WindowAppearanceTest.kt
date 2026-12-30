package cn.flc.bk

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class WindowAppearanceTest {
    private fun snapshot(preset: String) = WindowAppearance(AppearanceChoice("dark", preset), null)

    @Test fun readingOffTheWindowThreadRetainsTheCurrentFrameAndRejectsALateResult() = runBlocking {
        val window = Thread.currentThread()
        val revision = MutableStateFlow(0L)
        val owner = Job(coroutineContext.job)
        val first = snapshot("pine")
        val last = snapshot("rose")
        val slow = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val newest = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val current = windowAppearance(CoroutineScope(coroutineContext + owner), revision) {
            assertNotSame(window, Thread.currentThread())
            when (revision.value) {
                0L -> first
                1L -> {
                    slow.complete(Unit)
                    withContext(NonCancellable) { finish.await() }
                    snapshot("violet")
                }
                else -> {
                    newest.complete(Unit)
                    resume.await()
                    last
                }
            }
        }
        try {
            withTimeout(5_000) {
                assertSame(first, current.filterNotNull().first())
                revision.value = 1L
                slow.await()
                assertSame(first, current.value)
                revision.value = 2L
                finish.complete(Unit)
                newest.await()
                assertSame(first, current.value)
                resume.complete(Unit)
                assertSame(last, current.first { it == last })
            }
        } finally {
            finish.complete(Unit)
            resume.complete(Unit)
            owner.cancelAndJoin()
        }
    }

    @Test fun closingWindowCancelsItsPendingRead() = runBlocking {
        val owner = Job(coroutineContext.job)
        val reading = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val current = windowAppearance(CoroutineScope(coroutineContext + owner), MutableStateFlow(0L)) {
            try {
                reading.complete(Unit)
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        try {
            withTimeout(5_000) { reading.await() }
        } finally {
            owner.cancelAndJoin()
        }
        assertTrue(stopped.isCompleted)
        assertNull(current.value)
    }
}
