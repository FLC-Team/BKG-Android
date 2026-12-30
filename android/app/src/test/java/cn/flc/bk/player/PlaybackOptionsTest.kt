package cn.flc.bk.player

import cn.flc.bk.importLock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PlaybackOptionsTest {
    private val original = PlaybackOptions(PreloadPolicy(enabled = false), smooth = false, gapless = true,
        restartOnPreviousNearEnd = true, quality = "flac")

    @Test fun slowFirstReadYieldsAndPublishesOnTheCallerBeforeAnEditOrRestore() = runBlocking {
        val main = Thread.currentThread()
        val entered = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val steps = mutableListOf<String>()
        val startup = async(start = CoroutineStart.UNDISPATCHED) {
            initializePlaybackOptions({
                assertNotSame(main, Thread.currentThread())
                entered.complete(Unit)
                check(finish.await(5, TimeUnit.SECONDS))
                original
            }) { options ->
                assertSame(main, Thread.currentThread())
                assertTrue(importLock.isLocked)
                assertEquals(original, options)
                steps.add("applied")
            }
            steps.add("restore")
        }
        withTimeout(5_000) { entered.await() }
        val edit = async(start = CoroutineStart.UNDISPATCHED) { importLock.withLock { steps.add("edit") } }
        try {
            assertFalse(startup.isCompleted)
            assertFalse(edit.isCompleted)
            assertTrue(steps.isEmpty())
        } finally {
            finish.countDown()
        }
        startup.await()
        edit.await()
        assertEquals("applied", steps.first())
        assertEquals(listOf("edit", "restore"), steps.drop(1).sorted())
    }

    @Test fun aStartupJoiningAnImportCannotSeeItsUncommittedQualityOrNetworkPolicy() = runBlocking {
        val provisional = original.copy(preload = PreloadPolicy(unmeteredOnly = false), quality = "320")
        for (committed in listOf(false, true)) {
            var persisted = provisional
            var applied: PlaybackOptions? = null
            var reads = 0
            val startup = importLock.withLock {
                val job = async(start = CoroutineStart.UNDISPATCHED) {
                    initializePlaybackOptions({ reads++; persisted }) { applied = it }
                }
                assertFalse(job.isCompleted)
                assertEquals(0, reads)
                assertNull(applied)
                if (!committed) persisted = original
                job
            }
            startup.await()
            assertEquals(1, reads)
            assertEquals(if (committed) provisional else original, applied)
        }
    }
}
