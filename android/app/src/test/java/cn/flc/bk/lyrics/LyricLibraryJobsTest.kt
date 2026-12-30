package cn.flc.bk.lyrics

import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** suspendCoroutine simulates a document provider which ignores job cancellation.
 * No timers, providers, documents or playback sessions are required.
 */
class LyricLibraryJobsTest {
    @Test fun lateSuccessAndFailureNeitherPublishNorUnlockAReplacementRead() = runBlocking {
        withTimeout(5_000) {
            for (failed in listOf(false, true)) {
                val jobs = LyricLibraryJobs(this)
                val pending = CompletableDeferred<Continuation<Unit>>()
                val finished = CompletableDeferred<Unit>()
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val effects = mutableListOf<String>()
                jobs.start(true, { effects += "late error" }) {
                    try {
                        suspendCoroutine<Unit> { pending.complete(it) }
                        jobs.finishRead()
                        effects += "late result"
                    } finally {
                        finished.complete(Unit)
                    }
                }
                val provider = pending.await()
                assertTrue(jobs.busy && jobs.reading)
                jobs.cancelRead()
                assertFalse(jobs.busy || jobs.reading)
                jobs.start(true, { fail("unexpected error") }) {
                    started.complete(Unit)
                    release.await()
                    jobs.finishRead()
                }
                started.await()
                if (failed) provider.resumeWithException(IllegalStateException()) else provider.resume(Unit)
                finished.await()
                assertTrue(effects.isEmpty())
                assertTrue(jobs.busy && jobs.reading)
                release.complete(Unit)
            }
        }
    }

    @Test fun userCancellationStopsAtCommitButClosingStillRetiresTheOperation() = runBlocking {
        withTimeout(5_000) {
            val jobs = LyricLibraryJobs(this)
            val committing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            var changed = false
            jobs.start(true, { fail("unexpected error") }) {
                jobs.finishRead()
                committing.complete(Unit)
                try {
                    release.await()
                    changed = true
                } finally {
                    stopped.complete(Unit)
                }
            }
            committing.await()
            jobs.cancelRead()
            assertTrue(jobs.busy)
            assertFalse(jobs.reading)
            jobs.start(true, { fail("duplicate write") }) { changed = true }
            jobs.close()
            stopped.await()
            assertFalse(jobs.busy || jobs.reading || changed)
        }
    }
}
