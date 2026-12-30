package cn.flc.bk.widget

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class WidgetDisplayTest {
    private class Read(val job: Job, val result: CompletableDeferred<String?> = CompletableDeferred())

    /** A provider can return after cancellation. Unconfined delivery makes each handoff synchronous. */
    private class Launcher : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var ids = intArrayOf(1)
        var owner: Any? = Any()
        var track = Track("sample", "Example")
        var playing = false
        var interrupted = false
        var revision = 0
        var acceptsUpdates = true
        val reads = mutableListOf<Read>()
        val images = mutableListOf<String?>()
        var action: String? = null
        var shown = emptyList<Int>()
        val display = WidgetDisplay<String>(
            scope, installed = { ids },
            current = { owner?.let { WidgetContent(it, track, playing, "cover", revision, interrupted) } },
            render = { targets, _, image, id ->
                if (acceptsUpdates) {
                    shown = targets.toList()
                    images.add(image)
                    action = id
                }
                acceptsUpdates
            },
            read = {
                val read = Read(currentCoroutineContext().job)
                reads.add(read)
                withContext(NonCancellable) { read.result.await() }
            }
        )

        override fun close() {
            scope.cancel()
            reads.forEach { it.result.complete(null) }
        }
    }

    @Test fun interruptionAndRecoveryExpireControlsButRetainTheCover() = Launcher().use {
        it.playing = true
        it.display.update()
        val pause = checkNotNull(it.action)
        it.interrupted = true
        assertFalse(it.display.accepts(pause))
        it.display.update()
        val cancel = checkNotNull(it.action)
        assertTrue(it.display.accepts(cancel))
        it.reads.single().result.complete("cover")
        assertTrue(it.display.accepts(cancel))
        it.interrupted = false
        assertFalse(it.display.accepts(cancel))
        it.display.update()
        assertFalse(it.display.accepts(pause))
        assertEquals("cover", it.images.last())
        assertEquals(1, it.reads.size)
    }

    @Test fun focusChangesDoNotRetryAnUnavailablePicture() = Launcher().use {
        it.playing = true
        it.display.update()
        it.reads.single().result.complete(null)
        val old = checkNotNull(it.action)
        it.interrupted = true
        it.display.update()
        assertFalse(it.display.accepts(old))
        it.interrupted = false
        it.display.update()
        assertEquals(1, it.reads.size)
        it.revision++
        it.display.update()
        assertEquals(2, it.reads.size)
    }

    @Test fun absentOrUnreachableLauncherDoesNotReadCovers() = Launcher().use {
        it.ids = intArrayOf()
        it.display.update()
        it.playing = true
        it.display.update()
        it.ids = intArrayOf(1)
        it.acceptsUpdates = false
        it.display.update()
        assertTrue(it.images.isEmpty())
        assertTrue(it.reads.isEmpty())
        it.acceptsUpdates = true
        it.display.update()
        assertEquals(1, it.reads.size)
    }

    @Test fun deletingOneCopyKeepsTheOtherAndItsPendingImage() = Launcher().use {
        it.ids = intArrayOf(1, 2)
        it.display.update()
        val action = checkNotNull(it.action)
        it.display.deleted(intArrayOf(1))
        it.ids = intArrayOf(2)
        assertTrue(it.display.accepts(action))
        assertTrue(it.reads.single().job.isActive)
        it.reads.single().result.complete("picture")
        assertEquals(listOf(2), it.shown)
        assertEquals(action, it.action)
        assertEquals("picture", it.images.last())
        it.playing = true
        it.display.update()
        assertFalse(it.display.accepts(action))
        assertEquals("picture", it.images.last())
        assertEquals(1, it.reads.size)
    }

    @Test fun resizingOneCopyNeverRetriesOrCancelsAnotherRead() = Launcher().use { launcher ->
        launcher.ids = intArrayOf(1, 2)
        launcher.display.update()
        val token = checkNotNull(launcher.action)
        val read = launcher.reads.single()
        val pictures = mutableListOf<String?>()
        fun resize() = launcher.display.resize(2) { state, image, id ->
            assertEquals(launcher.track, state?.track)
            assertEquals(token, id)
            pictures.add(image)
        }
        resize()
        assertTrue(read.job.isActive)
        read.result.complete(null)
        resize()
        assertEquals(1, launcher.reads.size)
        assertEquals(listOf(null, null), pictures)
        launcher.display.resize(3) { _, _, _ -> fail("Removed copy was redrawn") }
        assertTrue(launcher.display.accepts(token))
        assertEquals(1, launcher.images.size)
    }

    @Test fun resizeOnlyReusesAnImageForTheCurrentSessionAndRevision() = Launcher().use { launcher ->
        launcher.display.update()
        val token = checkNotNull(launcher.action)
        launcher.reads.single().result.complete("picture")
        val pictures = mutableListOf<String?>()
        val ids = mutableListOf<String?>()
        fun resize() = launcher.display.resize(1) { _, image, id ->
            pictures.add(image)
            ids.add(id)
        }
        resize()
        launcher.revision++
        resize()
        launcher.display.update()
        launcher.reads.last().result.complete("new picture")
        launcher.owner = Any()
        resize()
        assertFalse(launcher.display.accepts(token))
        launcher.owner = null
        resize()
        assertEquals(listOf("picture", null, null, null), pictures)
        assertEquals(listOf(token, token), ids.take(2))
        assertNotNull(ids[2])
        assertNotEquals(token, ids[2])
        assertNull(ids[3])
        assertFalse(launcher.display.accepts(ids[2]))
        assertEquals(2, launcher.reads.size)
    }

    @Test fun lastRemovalCancelsReadAndRejectsLateReturnAfterImmediateReadd() = Launcher().use {
        it.display.update()
        val old = checkNotNull(it.action)
        val first = it.reads.single()
        // The manager still reports the just-deleted ID.
        it.display.deleted(intArrayOf(1))
        assertTrue(first.job.isCancelled)
        assertFalse(it.display.accepts(old))
        it.ids = intArrayOf(2)
        it.display.update()
        val next = checkNotNull(it.action)
        assertNotEquals(old, next)
        first.result.complete("retired")
        assertEquals(listOf(null, null), it.images)
        assertTrue(it.display.accepts(next))
        it.reads.last().result.complete("current")
        assertEquals("current", it.images.last())
    }

    @Test fun disabledWhilePausedDropsTheImageAndInvalidatesControls() = Launcher().use {
        it.display.update()
        it.reads.single().result.complete("picture")
        val old = checkNotNull(it.action)
        it.display.clear()
        it.display.clear()
        assertFalse(it.display.accepts(old))
        it.display.update()
        assertNotEquals(old, it.action)
        assertNull(it.images.last())
        assertEquals(2, it.reads.size)
        it.display.clear()
        assertTrue(it.reads.last().job.isCancelled)
    }

    @Test fun lateCompletionRechecksTheLauncherBeforeRetainingAnImage() = Launcher().use {
        it.display.update()
        val old = checkNotNull(it.action)
        it.ids = intArrayOf()
        it.reads.single().result.complete("removed")
        assertFalse(it.display.accepts(old))
        assertEquals(listOf<String?>(null), it.images)
        it.ids = intArrayOf(2)
        it.display.update()
        assertNull(it.images.last())
        assertEquals(2, it.reads.size)
    }

    @Test fun loginReplacementRejectsOldActionsAndPicturesBeforeTheCollectorRuns() = Launcher().use {
        it.display.update()
        val old = checkNotNull(it.action)
        it.owner = Any()
        assertFalse(it.display.accepts(old))
        it.reads.single().result.complete("previous account")
        assertEquals(listOf<String?>(null), it.images)
        it.display.update()
        assertNotEquals(old, it.action)
        it.reads.last().result.complete("new account")
        assertEquals("new account", it.images.last())
        it.owner = null
        it.display.update()
        assertNull(it.images.last())
        assertNull(it.action)
    }

    @Test fun replacingTheSongOrRescanningCancelsTheOldReader() = Launcher().use {
        it.display.update()
        it.track = Track("another", "Example")
        it.display.update()
        it.revision++
        it.display.update()
        assertEquals(3, it.reads.size)
        assertTrue(it.reads.first().job.isCancelled)
        assertTrue(it.reads[1].job.isCancelled)
        it.reads.last().result.complete("rescanned")
        it.reads[1].result.complete("older")
        it.reads.first().result.complete("oldest")
        assertEquals(listOf(null, null, null, "rescanned"), it.images)
    }
}
