package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PersonalLibraryTest {
    @Test fun recentSelectionsSurviveOnlyConfirmedContinuationPages() = runBlocking {
        val first = Track("kg:one", "合成首行", hash = "a".repeat(32))
        val second = first.copy(title = "第二次收听")
        val third = first.copy(title = "第三次收听")
        val locked = Track("restricted:sheet:1", "不可用")
        val initial = listOf(first, locked, second)
        var attempt = 0
        val pages = PersonalPages(this) { after ->
            when (++attempt) {
                1 -> initial to "more"
                2 -> error("续页失败")
                3 -> {
                    assertEquals("more", after)
                    listOf(third) to "last"
                }
                4 -> emptyList<Track>() to ""
                5 -> error("刷新失败")
                else -> {
                    assertEquals("", after)
                    initial to "more"
                }
            }
        }
        val dispatched = mutableListOf<List<Track>>()
        fun CatalogSongRows.actions(window: PersonalWindow<Track>) =
            CatalogSongActions(this, SongSelection(input, SelectableSongs(slots, slots)), true,
                { pages.window === window }, { fail("Unexpected playback") }, { _, songs -> dispatched.add(songs) })
        pages.load()
        yield()
        val start = pages.window
        val rows = CatalogSongRows(start.rows, start.page)
        rows.actions(start).toggle(2)
        val old = rows.actions(start)
        assertFalse(old.selected(0))
        assertFalse(old.selectable(1))
        assertTrue(old.selected(2))
        pages.load(append = true)
        yield()
        assertSame(start, pages.window)
        pages.retry()
        yield()
        val more = pages.window
        assertNotSame(start, more)
        assertSame(start.firstPage, more.firstPage)
        assertEquals(2, more.page)
        old.batch(SongBatchAction.Play)
        assertTrue(dispatched.isEmpty())
        val appended = CatalogSongRows(more.rows, more.page, rows)
        val selected = appended.actions(more)
        assertTrue(selected.selected(2))
        assertFalse(selected.selected(3))
        selected.toggle(0)
        appended.actions(more).toggle(3)
        pages.load(append = true)
        yield()
        val end = pages.window
        assertFalse(pages.more)
        assertSame(more.firstPage, end.firstPage)
        assertEquals(3, end.page)
        val finalRows = CatalogSongRows(end.rows, end.page, appended)
        pages.load()
        yield()
        assertSame(end, pages.window)
        val finalSelection = finalRows.actions(end)
        finalSelection.batch(SongBatchAction.Add)
        assertEquals(listOf(first, second, third), dispatched.single())
        assertSame(third, dispatched.single().last())
        pages.retry()
        yield()
        assertNotSame(end.firstPage, pages.window.firstPage)
        assertEquals(1, pages.window.page)
        assertSame(initial, pages.rows)
        finalSelection.batch(SongBatchAction.Next)
        assertEquals(1, dispatched.size)
        val refreshed = pages.window
        pages.load()
        yield()
        assertSame(initial, pages.rows)
        assertNotSame(refreshed.firstPage, pages.window.firstPage)
        pages.invalidate()
        assertFalse(pages.loaded)
        assertEquals(0, pages.window.page)
    }

    @Test fun invalidatingFollowsDropsTheCursorAndLateFailures() = runBlocking {
        var calls = 0
        val pages = PersonalPages(this) { cursor ->
            when (++calls) {
                1 -> listOf("old") to "a"
                2 -> try {
                    assertEquals("a", cursor)
                    awaitCancellation()
                } catch (_: CancellationException) {
                    withContext(NonCancellable) { yield() }
                    error("stale")
                }
                else -> {
                    assertEquals("", cursor)
                    listOf("new") to ""
                }
            }
        }
        pages.load()
        yield()
        pages.load(true)
        yield()
        pages.invalidate()
        assertFalse(pages.more)
        assertTrue(pages.rows.isEmpty())
        pages.load()
        repeat(4) { yield() }
        assertEquals(listOf("new"), pages.rows)
        assertNull(pages.error)
    }

    @Test fun usesOnlyValidCatalogueIdsFromFirstTenFavorites() {
        fun song(id: String) = Track("kg:$id", "示例", audioId = id)
        val input = listOf(song("12"), song("12"), song("0"), song("-5"), song("6.2"),
            song("4").copy(uri = "content://example/4"), song("55").copy(id = "cloud:7"),
            song("9007199254740992"), song("9"), song("9007199254740991"), song("13"))
        assertEquals(listOf("12", "9", "9007199254740991"), recommendationIds(input))
        assertTrue(recommendationIds(emptyList()).isEmpty())
    }

    @Test fun retriesTheSamePageAndRetainsRepeatedPlayEvents() = runBlocking {
        val requests = mutableListOf<String>()
        val pages = PersonalPages(this) { cursor ->
            requests.add(cursor)
            if (requests.size == 2) error("网络暂不可用")
            listOf("same") to if (cursor.isEmpty()) "opaque/123" else ""
        }
        pages.load()
        pages.load()
        yield()
        assertEquals(listOf(""), requests)
        assertTrue(pages.more)
        pages.load(true)
        yield()
        assertEquals("网络暂不可用", pages.error)
        assertEquals(listOf("same"), pages.rows)
        pages.retry()
        yield()
        assertEquals(listOf("", "opaque/123", "opaque/123"), requests)
        assertEquals(listOf("same", "same"), pages.rows)
        assertNull(pages.error)
        assertFalse(pages.more)
        pages.load(true)
        yield()
        assertEquals(3, requests.size)
    }

    @Test fun rejectsCyclesAndRefreshReplacesTheOldWindowOnlyOnSuccess() = runBlocking {
        var first = 0
        val pages = PersonalPages(this) { after ->
            when (after) {
                "a" -> listOf(2) to "b"
                "b" -> listOf(3) to "a"
                else -> when (++first) {
                    1 -> listOf(1) to "a"
                    2 -> emptyList<Int>() to "c"
                    else -> listOf(4) to "a"
                }
            }
        }
        pages.load()
        yield()
        repeat(2) { pages.load(true); yield() }
        assertNotNull(pages.error)
        assertEquals(listOf(1, 2), pages.rows)
        pages.load()
        yield()
        assertNotNull(pages.error)
        assertEquals(listOf(1, 2), pages.rows)
        pages.retry()
        yield()
        assertNull(pages.error)
        assertEquals(listOf(4), pages.rows)
    }

    @Test fun cancelledOwnerNeverPublishesDelayedResults() = runBlocking {
        val owner = Job(coroutineContext.job)
        val pages = PersonalPages<String>(CoroutineScope(coroutineContext + owner)) {
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                // Simulate late native work after a user switches accounts.
                withContext(NonCancellable) { yield() }
                listOf("previous") to ""
            }
        }
        pages.load()
        yield()
        owner.cancelAndJoin()
        assertFalse(pages.loading || pages.loaded)
        assertNull(pages.error)
    }
}
