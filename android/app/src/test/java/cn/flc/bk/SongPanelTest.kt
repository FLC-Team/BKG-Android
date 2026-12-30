package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.CollectionInfo
import uniffi.bk_core.Comment
import uniffi.bk_core.CommentPage

class SongPanelTest {
    private val hash = "a".repeat(32)
    private val source = Track("kg:$hash:0:7", "标题", hash = hash, audioId = "0", albumId = "7")
    private val song = source.copy(id = "kg:$hash:19:7", audioId = "19")
    private val other = Track("kg::23:9", "合成版本", audioId = "23", albumId = "9")
    private fun note(id: String, room: String = "room") = Comment(id, room, "听众", "留言", "", 2)
    private fun page(vararg rows: Comment) = CommentPage(rows.toList(), rows.size,
        categories = listOf(CollectionInfo("9", "分类", "")), specialId = "room")
    private suspend fun SongPanel.Session.settle() = withTimeout(5000L) {
        while (discussion.feed.loading || versions.loading) delay(1)
    }

    @Test fun aPendingIdentityReadIsSharedAcrossLazyTabsAndResponsesStayOnTheirPage() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var lookups = 0
        val calls = mutableListOf<CommentQuery>()
        var related = 0
        val panel = SongPanel(this, { true }, {
            lookups++
            gate.await()
            song
        }, {
            calls.add(it)
            page(note("parent"))
        }) { id, n ->
            assertEquals("19", id)
            related++
            Results(listOf(other), total = 1, page = n)
        }
        panel.open(source, SongTab.COMMENTS)
        val visit = panel.session!!
        yield()
        assertNull(visit.versions.source)
        visit.select(SongTab.VERSIONS)
        visit.select(SongTab.COMMENTS)
        yield()
        assertEquals(1, lookups)
        gate.complete(Unit)
        visit.settle()
        assertEquals("19", calls.single().id)
        assertEquals(listOf(other), visit.versions.result.items)
        val parent = visit.discussion.feed
        visit.discussion.replies(parent.rows.single())
        visit.settle()
        val thread = visit.discussion.feed
        visit.select(SongTab.VERSIONS)
        visit.select(SongTab.COMMENTS)
        assertSame(thread, visit.discussion.feed)
        assertEquals(1, lookups)
        assertEquals(1, related)
        visit.back()
        assertSame(parent, visit.discussion.feed)
        assertTrue(visit.visible)
        visit.back()
        assertNull(panel.session)
        assertFalse(visit.visible)
        assertNull(visit.versions.source)
        assertFalse(visit.discussion.visible)
    }

    @Test fun aConflictingReleaseDoesNotSeedTheNextTabOrItsRetry() = runBlocking {
        var lookups = 0
        val queries = mutableListOf<String>()
        val panel = SongPanel(this, { true }, {
            if (++lookups == 1) song.copy(albumId = "8") else song
        }, { queries += it.id; page() }) { id, n ->
            queries += id
            Results(page = n)
        }
        panel.open(source, SongTab.VERSIONS)
        val visit = panel.session!!
        visit.settle()
        assertNotNull(visit.versions.error)
        assertTrue(queries.isEmpty())
        visit.select(SongTab.COMMENTS)
        visit.settle()
        visit.select(SongTab.VERSIONS)
        assertNotNull(visit.versions.error)
        visit.versions.retry()
        visit.settle()
        assertEquals(2, lookups)
        assertEquals(listOf("19", "19"), queries)
        assertNull(visit.versions.error)
    }

    @Test fun lateResultsAndStaleCloseCannotReachReopenedOrSignedOutVisits() = runBlocking {
        var current = true
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val panel = SongPanel(this, { current }, { error("already has an id") }, { page() }) { _, n ->
            started.complete(Unit)
            withContext(NonCancellable) { gate.await() }
            Results(listOf(other), total = 1, page = n)
        }
        for (invalid in listOf(song.copy(id = "cloud:1"), song.copy(uri = "content://local"))) {
            panel.open(invalid, SongTab.COMMENTS)
            assertNull(panel.session)
        }
        panel.open(song, SongTab.VERSIONS)
        val old = panel.session!!
        withTimeout(5000) { started.await() }
        panel.close()
        panel.open(song, SongTab.COMMENTS)
        val next = panel.session!!
        old.select(SongTab.COMMENTS)
        old.back()
        old.dismiss()
        assertSame(next, panel.session)
        next.select(SongTab.VERSIONS)
        yield()
        current = false
        gate.complete(Unit)
        next.settle()
        assertFalse(next.visible)
        assertTrue(old.versions.result.items.isEmpty())
        assertTrue(next.versions.result.items.isEmpty())
        panel.close()
        panel.open(song, SongTab.COMMENTS)
        assertNull(panel.session)
    }

    @Test fun revisitingRepliesRetainsRecentThreadsByPartitionOnlyForTheCurrentSource() = runBlocking {
        val reads = mutableListOf<ReplyKey>()
        val main = List(10) { note("same", "room-$it") }
        val panel = SongPanel(this, { true }, { error("already has an id") }, { request ->
            val thread = request.reply
            if (thread == null) page(*main.toTypedArray()) else {
                reads.add(thread)
                page(note("reply", thread.special))
            }
        }) { _, _ -> error("versions must stay idle") }
        panel.open(song, SongTab.COMMENTS)
        val visit = panel.session!!
        visit.settle()
        val browser = visit.discussion
        val feed = browser.feed
        suspend fun enter(index: Int): CommentFeed {
            browser.replies(feed.rows[index])
            visit.settle()
            assertEquals("room-$index", browser.feed.rows.single().specialId)
            return browser.feed
        }
        val first = enter(0)
        first.offset = 57
        visit.back()
        assertSame(first, enter(0))
        assertEquals(57, browser.feed.offset)
        visit.back()
        for (n in 1..9) { enter(n); visit.back() }
        assertNotSame(first, enter(0))
        assertEquals(11, reads.size)
        panel.open(other, SongTab.COMMENTS)
        val fresh = panel.session!!
        fresh.settle()
        fresh.discussion.replies(fresh.discussion.feed.rows.first())
        fresh.settle()
        assertEquals(12, reads.size)
        assertNotSame(browser.feed, fresh.discussion.feed)
    }
}
