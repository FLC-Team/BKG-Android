package cn.flc.bk

import cn.flc.bk.player.Track
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LocalFileCheckTest {
    private fun song(n: Int): Track {
        val uri = "content://example.test/document/$n"
        return Track("local:$uri", "样本 $n", uri = uri)
    }

    @Test fun readsOnlyLocalRowsAndGroupsFailuresWithoutKeepingExceptionText() = runBlocking {
        val rows = (1..7).map(::song) + listOf(
            song(8).copy(id = "cloud:other:8"), song(9).copy(hash = "not-local"),
            song(10).copy(uri = "https://example.invalid/not-local"),
            song(11).copy(uri = "content://example.test/document/11?private=1")
        )
        val seen = mutableListOf<Int>()
        val check = LocalFileCheck(rows, 3)
        assertEquals(FileCheckState.READY, check.state)
        coroutineScope {
            check.start(this, { true }, { rows }) { raw ->
                val index = raw.substringAfterLast('/').toInt()
                seen += index
                when (index) {
                    1 -> 16L
                    2 -> throw SecurityException(raw)
                    3 -> throw FileNotFoundException(raw)
                    4 -> 0L
                    5 -> null
                    6 -> throw IOException(raw)
                    else -> -1L // A provider may open successfully without a known length.
                }
            }
            check.start(this, { true }, { rows }) { error("duplicate check") }
        }
        assertEquals((1..7).toList(), seen)
        assertEquals(FileCheckState.COMPLETE, check.state)
        assertEquals(rows.size, check.done.value)
        assertEquals(listOf(1), check.issues[LocalFileIssue.PERMISSION])
        assertEquals(listOf(2), check.issues[LocalFileIssue.UNAVAILABLE])
        assertEquals(listOf(3), check.issues[LocalFileIssue.EMPTY])
        assertEquals(listOf(4, 5, 7, 8, 9, 10), check.issues[LocalFileIssue.UNKNOWN])
        assertFalse(check.issues.toString().contains("content://"))
        assertFalse(check.toString().contains("example.test"))
    }

    @Test fun changingAReferenceOrRegrantingTheSameUriInvalidatesTheWholeReport() = runBlocking {
        val rows = (1..3).map(::song)
        val moved = rows.toMutableList().apply { set(0, first().copy(uri = song(4).uri)) }
        val check = LocalFileCheck(rows, 5)
        assertTrue(check.matches(rows.toList(), 5))
        assertFalse(check.matches(rows, 6))
        assertFalse(check.matches(moved, 5))
        coroutineScope { check.start(this, { true }, { moved }) { throw SecurityException() } }
        assertEquals(FileCheckState.CHANGED, check.state)
        assertTrue(check.issues.isEmpty())
        val failed = LocalFileCheck(rows, 9)
        coroutineScope { failed.start(this, { true }, { throw IOException("private") }) { 0L } }
        assertEquals(FileCheckState.FAILED, failed.state)
        assertTrue(failed.issues.isEmpty())
    }

    @Test fun stopDiscardsPartialFailuresEvenWhenTheProviderReturnsLate() = runBlocking {
        val rows = (1..5).map(::song)
        val check = LocalFileCheck(rows, 1)
        val blocked = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var reads = 0
        coroutineScope {
            check.start(this, { true }, { error("cancelled") }) {
                if (++reads == 2) {
                    blocked.complete(Unit)
                    withContext(NonCancellable) { withTimeout(3_000) { finish.await() } }
                }
                0L
            }
            try {
                withTimeout(2_000) { blocked.await() }
                assertEquals(1, check.done.value)
                check.stop()
                assertEquals(FileCheckState.STOPPED, check.state)
            } finally { finish.complete(Unit) }
        }
        assertEquals(2, reads)
        assertEquals(1, check.done.value)
        assertTrue(check.issues.isEmpty())
    }

    @Test fun accountSwitchAndProviderCancellationNeverBecomeBadFileReports() = runBlocking {
        val rows = (1..3).map(::song)
        var current = true
        val retired = LocalFileCheck(rows, 1)
        coroutineScope {
            retired.start(this, { current }, { error("retired") }) {
                current = false
                null
            }
        }
        assertEquals(FileCheckState.CHANGED, retired.state)
        assertEquals(0, retired.done.value)
        assertTrue(retired.issues.isEmpty())
        val cancelled = LocalFileCheck(rows, 2)
        coroutineScope {
            cancelled.start(this, { true }, { rows }) { throw CancellationException("cancelled") }
        }
        assertEquals(FileCheckState.STOPPED, cancelled.state)
        assertTrue(cancelled.issues.isEmpty())
    }
}
