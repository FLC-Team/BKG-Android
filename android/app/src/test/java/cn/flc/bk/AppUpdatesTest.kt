package cn.flc.bk

import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class AppUpdatesTest {
    private val release = UpdateRelease(123, "v1.1.0", "", "", false,
        UpdateAsset(1, "BetterKuGou-Android-1.1.0-x86_64.apk", 42, "a".repeat(64)))
    private val update = ReleaseCheck(release, mirror = false, channelEmpty = false)

    /** Virtual timers drive the actual service. The single test thread owns UI and worker continuations. */
    private inner class Session(val scope: CoroutineScope, var stored: UpdateOptions) {
        val ticks = Channel<Pair<Long, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        val requests = mutableListOf<UpdateOptions>()
        var downloads = 0
        var persist: (UpdateOptions) -> Boolean = { true }
        var discover: suspend (UpdateOptions) -> ReleaseCheck = { update }
        var transfer: suspend ((Long) -> Unit) -> File = { File("verified.apk") }
        val service = AppUpdates(scope, "1.0.0", { stored }, {
            stored = it
            persist(it)
        }, check = {
            requests += it
            discover(it)
        }, download = { version, _, progress ->
            downloads++
            version to transfer(progress)
        }, validate = { _, _ -> fail("installation requires an explicit tap") },
            open = { _, _ -> error("must not launch installer automatically") },
            io = scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as CoroutineDispatcher,
            wait = { time ->
                val trigger = CompletableDeferred<Unit>()
                ticks.send(time to trigger)
                trigger.await()
            })

        suspend fun tick(expected: Long) {
            val (ms, trigger) = ticks.receive()
            assertEquals(expected, ms)
            trigger.complete(Unit)
            yield()
        }

        suspend fun save(next: UpdateOptions) {
            service.save(stored, next)
            service.state.first { !it.saving }
        }

        suspend fun idle() = service.state.first { it.operation == null }
    }

    private fun exercise(
        options: UpdateOptions = UpdateOptions(), test: suspend Session.() -> Unit
    ) = runBlocking {
        withTimeout(4_000) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            try {
                val session = Session(scope, options)
                session.service.start()
                session.service.state.first { it.options != null }
                session.test()
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun initialCheckAndRepeatsAreSharedAndManualDoesNotMoveTheTimer() = exercise {
        assertEquals(UpdateOptions(false, true, false, DEFAULT_UPDATE_MIRROR), stored)
        service.start()
        service.checkNow()
        service.checkNow()
        assertEquals(release, idle().release)
        assertEquals(1, requests.size)
        tick(10_000)
        idle()
        tick(86_400_000)
        idle()
        assertEquals(3, requests.size)
        assertEquals(0, downloads)
        assertTrue(requests.none { it.beta })
    }

    @Test fun disablingAutoCheckOnlyStopsTheScheduledTask() = exercise {
        discover = { awaitCancellation() }
        tick(10_000)
        service.state.first { it.operation == UpdateOperation.CHECK }
        save(stored.copy(autoCheck = false))
        assertNull(idle().checkedAt)
        save(stored.copy(autoCheck = true))
        service.checkNow()
        save(stored.copy(autoCheck = false))
        assertEquals(UpdateOperation.CHECK, service.state.value.operation)
        service.cancel()
        assertNull(idle().result)
    }

    @Test fun channelInvalidatesCancelledResultsEvenWhenAutomaticChecksAreOff() = exercise(UpdateOptions(autoCheck = false)) {
        val running = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        discover = { options ->
            if (!options.beta) {
                running.complete(Unit)
                withContext(NonCancellable) { finish.await() }
                ReleaseCheck(null, false, true)
            } else update
        }
        service.checkNow()
        running.await()
        save(stored.copy(beta = true))
        finish.complete(Unit)
        assertEquals(release, idle().release)
        assertEquals(listOf(false, true), requests.map { it.beta })
        save(stored.copy(mirror = "https://mirror.mycdn.org/"))
        assertNull(idle().result)
        assertEquals(2, requests.size)
    }

    @Test fun failedWriteRevertsAndNeverChangesSourceOrSchedulesWork() = exercise {
        persist = { !it.beta }
        save(stored.copy(beta = true))
        val state = idle()
        assertEquals(UpdateOptions(), stored)
        assertEquals(stored, state.options)
        assertNotNull(state.preferenceError)
        assertTrue(requests.isEmpty())
        service.save(stored, stored.copy(mirror = "http://unknown.org/"))
        assertEquals(DEFAULT_UPDATE_MIRROR, stored.mirror)
    }

    @Test fun cancellationSuppressesFutureAutomaticDownloadsAndDiscardsLateProgress() = exercise {
        lateinit var late: (Long) -> Unit
        transfer = {
            late = it
            it(12)
            awaitCancellation()
        }
        service.checkNow()
        val checkId = service.state.value.taskId
        idle()
        save(stored.copy(autoDownload = true))
        service.state.first { it.received == 12L }
        service.cancel(checkId)
        assertEquals(UpdateOperation.DOWNLOAD, service.state.value.operation)
        service.cancel()
        late(37)
        service.checkNow()
        assertEquals(0L, idle().received)
        assertEquals(1, downloads)
        transfer = { File("verified.apk") }
        service.downloadNow(release)
        assertNotNull(idle().file)
        assertEquals(2, downloads)
    }

    @Test fun automaticDownloadWaitsForValidPackageAndNeverInstalls() = exercise(UpdateOptions(autoDownload = true)) {
        discover = { update.copy(release = release.copy(asset = null)) }
        service.checkNow()
        assertNull(idle().file)
        assertEquals(0, downloads)
        discover = { update }
        service.checkNow()
        assertNotNull(idle().file)
        service.checkNow()
        assertNotNull(idle().file)
        assertEquals(1, downloads)
        discover = { throw IOException("无法核对更新") }
        service.checkNow()
        assertEquals("无法核对更新", idle().error)
        assertNotNull(idle().file)
    }

    @Test fun malformedOrAmbiguousMirrorPrefixesAreNeverUsed() {
        assertEquals("https://cdn.host.org/x/", normalizeUpdateMirror(" https://CDN.host.org/x "))
        for (bad in listOf("ftp://cdn.org", "https://user:pass@cdn.org", "https://localhost",
            "https://127.0.0.1", "https://[::1]", "https://cdn.org:8888", "https://cdn.org/?prefix=",
            "https://domain.local/", "https://github.com", "https://github.com./", "https://api.github.com/",
            "https://objects.githubusercontent.com/", "https://cdn.org/path#https://x.org/")) {
            assertNull(bad, normalizeUpdateMirror(bad))
        }
    }
}
