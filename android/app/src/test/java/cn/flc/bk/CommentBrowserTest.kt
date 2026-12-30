package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.CollectionInfo
import uniffi.bk_core.Comment
import uniffi.bk_core.CommentPage

/** All calls are synthetic. No client, account or device is needed. */
class CommentBrowserTest {
    private val song = Track("kg:fixture", "示例", audioId = "123", hash = "a".repeat(32))
    private val option = CollectionInfo("7", "场景", "")
    private val category = CommentFilter(category = "7")
    private val word = CommentFilter(word = "雨天")
    private fun note(tid: String, special: String = "", text: String = "文字") =
        Comment(tid, special, "听众", text, "1687456000", 0)
    private fun initial(vararg rows: Comment) = CommentPage(
        rows.toList(), rows.size, categories = listOf(option), hotWords = listOf("雨天"), specialId = "floor-A"
    )

    private fun CoroutineScope.browser(read: suspend (CommentQuery) -> CommentPage) =
        CommentBrowser(this, { true }, { error("unexpected lookup") }, read)

    private suspend fun CommentBrowser.settle() = withTimeout(5000L) {
        while (feed.loading) delay(1L)
    }

    @Test fun privateResourcesAndInvalidIdentifiersNeverReachTheTransport() = runBlocking {
        var called = 0
        val browser = browser { called++; initial() }
        for (track in listOf(
            song.copy(id = "local:2"), song.copy(uri = "content://fixture/2"),
            song.copy(id = "cloud:fixture:2"), song.copy(audioId = "0", hash = "abc"),
            song.copy(audioId = "123&other=x", hash = null)
        )) {
            assertFalse(track.canReadComments())
            browser.open(track)
        }
        for (type in Kind.entries - setOf(Kind.ALBUM, Kind.PLAYLIST)) browser.open(type, option)
        for (bad in listOf("0", "null", "undefined", "bad/path", "a".repeat(129))) {
            browser.open(Kind.PLAYLIST, option.copy(id = bad))
        }
        for (bad in listOf("0", "010", "9007199254740992", "a3")) browser.open(Kind.ALBUM, option.copy(id = bad))
        yield()
        assertFalse(browser.visible)
        assertEquals(0, called)
    }

    @Test fun resolvesOnlyAnExactHashOncePerDialogAndRecoversAfterFailure() = runBlocking {
        var lookups = 0
        val requests = mutableListOf<CommentQuery>()
        val browser = CommentBrowser(this, { true }, { hash ->
            assertEquals(song.hash, hash)
            if (++lookups == 1) song.copy(hash = "b".repeat(32)) else song
        }) { query -> requests.add(query); initial() }
        browser.open(song.copy(audioId = ""))
        browser.settle()
        assertNotNull(browser.feed.error)
        assertTrue(requests.isEmpty())
        browser.load()
        browser.settle()
        browser.select(category)
        browser.settle()
        assertEquals(2, lookups)
        assertEquals(listOf("123", "123"), requests.map { it.id })
        assertEquals(listOf(CommentFilter(), category), requests.map { it.filter })
    }

    @Test fun conflictingAlbumNeverReachesTheCommentsApiOrGetsCachedForRetry() = runBlocking {
        var lookups = 0
        val ids = mutableListOf<String>()
        val browser = CommentBrowser(this, { true }, {
            if (++lookups == 1) song.copy(audioId = "83", albumId = "8") else song.copy(albumId = "7")
        }) { query -> ids.add(query.id); initial() }
        browser.open(song.copy(audioId = "0", albumId = "7"))
        browser.settle()
        assertTrue(ids.isEmpty())
        assertNotNull(browser.feed.error)
        browser.load()
        browser.settle()
        assertEquals(2, lookups)
        assertEquals(listOf("123"), ids)
        assertNull(browser.feed.error)
    }

    @Test fun returningFromRepliesRestoresTheExactParentFilterPagePositionAndCount() = runBlocking {
        val calls = mutableListOf<CommentQuery>()
        val browser = browser { query ->
            calls.add(query)
            when {
                query.reply != null -> CommentPage(listOf(note(""), note("")), 2)
                query.filter == category && query.page == 1 -> CommentPage(listOf(note("first")), 2)
                query.filter == category -> CommentPage(listOf(note("last", "floor-B")), 2)
                query.filter == word -> CommentPage(emptyList(), 0)
                else -> initial(note("base"))
            }
        }
        browser.open(song)
        browser.settle()
        val initialPage = browser.feed
        initialPage.index = 3
        browser.select(category)
        browser.settle()
        browser.load()
        browser.settle()
        val parent = browser.feed
        assertEquals(2, parent.page)
        assertEquals(2, parent.total)
        assertEquals(1, browser.total)
        parent.index = 2
        parent.offset = 56
        assertEquals(ReplyKey("first", "floor-A"), browser.replyKey(parent.rows.first()))
        browser.replies(parent.rows.last())
        browser.settle()
        assertEquals(ReplyKey("last", "floor-B"), calls.last().reply)
        assertEquals(CommentFilter(), calls.last().filter)
        assertEquals(2, browser.feed.rows.size)
        assertNull(browser.replyKey(parent.rows.first()))
        browser.back()
        assertSame(parent, browser.feed)
        assertEquals(category, browser.filter)
        assertEquals(2, browser.feed.index)
        assertEquals(56, browser.feed.offset)
        browser.select(word)
        browser.settle()
        assertEquals(word, calls.last().filter)
        assertTrue(browser.feed.rows.isEmpty())
        assertNull(browser.feed.error)
        browser.select(category)
        assertSame(parent, browser.feed)
        browser.select(CommentFilter())
        assertSame(initialPage, browser.feed)
        assertEquals(3, browser.feed.index)
        assertEquals(5, calls.size)
        browser.back()
        assertFalse(browser.visible)
        assertTrue(browser.feed.rows.isEmpty())
    }

    @Test fun albumAndPublicPlaylistHaveNoFiltersOrReplyRequests() = runBlocking {
        val calls = mutableListOf<CommentQuery>()
        val browser = browser { calls.add(it); initial(note("tid", "partition")) }
        browser.open(Kind.ALBUM, option)
        browser.settle()
        browser.select(category)
        browser.replies(browser.feed.rows.first())
        assertTrue(browser.categories.isEmpty())
        assertTrue(browser.words.isEmpty())
        browser.open(Kind.PLAYLIST, option.copy(id = "PUBLIC_1-Z"))
        browser.settle()
        browser.select(word)
        browser.replies(browser.feed.rows.first())
        assertEquals(listOf("album" to "7", "playlist" to "PUBLIC_1-Z"), calls.map { it.kind to it.id })
        assertNull(browser.replyKey(browser.feed.rows.first()))
        assertFalse(browser.feed.more)
    }

    @Test fun pagedRepliesRetryTheSameThreadAndBackCancelsOnlyTheChild() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<CommentQuery>()
        val browser = browser { query ->
            calls.add(query)
            when (calls.size) {
                1 -> initial(note("parent"))
                2 -> CommentPage(listOf(note("reply-1")), 3)
                3 -> error("暂时无法连接")
                4 -> CommentPage(listOf(note("reply-2")), 3)
                else -> {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    CommentPage(listOf(note("reply-3")), 3)
                }
            }
        }
        browser.open(song)
        browser.settle()
        val parent = browser.feed
        browser.replies(parent.rows.single())
        browser.settle()
        val child = browser.feed
        browser.load()
        browser.settle()
        assertNotNull(child.error)
        assertEquals("reply-1", child.rows.single().tid)
        browser.load()
        browser.settle()
        assertNull(child.error)
        browser.load()
        withTimeout(5000L) { started.await() }
        browser.back()
        release.complete(Unit)
        yield()
        assertSame(parent, browser.feed)
        assertEquals(listOf("reply-1", "reply-2"), child.rows.map { it.tid })
        assertEquals(listOf(1, 1, 2, 2, 3), calls.map { it.page })
        assertTrue(calls.drop(1).all { it.reply == ReplyKey("parent", "floor-A") })
    }

    @Test fun noIdRowsAreKeptInOrderAndOnlyCompleteSongThreadsCanOpen() = runBlocking {
        val browser = browser {
            CommentPage(listOf(note(""), note(""), note("0"), note("abc"), note("abc"), note("xyz", "1")), 6)
        }
        browser.open(song)
        browser.settle()
        val rows = browser.feed.rows
        assertEquals(listOf("", "", "0", "abc", "xyz"), rows.map { it.tid })
        assertTrue(rows.take(4).all { browser.replyKey(it) == null })
        assertEquals(ReplyKey("xyz", "1"), browser.replyKey(rows.last()))
        browser.replies(rows.last().copy())
        assertNull(browser.feed.thread)
        assertFalse(browser.feed.more)
    }

    @Test fun aFailedOrRepeatedPageIsRetriedWithoutLosingRowsOrAdvancing() = runBlocking {
        val pages = mutableListOf<Int>()
        val browser = browser { query ->
            pages.add(query.page)
            when (pages.size) {
                1, 3 -> CommentPage(listOf(note("a")), 2)
                2 -> error("https://private.invalid/path")
                else -> CommentPage(listOf(note("b")), 2)
            }
        }
        browser.open(song)
        browser.load()
        browser.settle()
        repeat(2) {
            browser.load()
            browser.settle()
            assertNotNull(browser.feed.error)
            assertFalse(browser.feed.error.orEmpty().contains("private"))
            assertEquals(1, browser.feed.page)
            assertEquals("a", browser.feed.rows.single().tid)
        }
        browser.load()
        browser.settle()
        assertNull(browser.feed.error)
        assertFalse(browser.feed.more)
        browser.load()
        assertEquals(listOf(1, 2, 2, 2), pages)
        assertEquals(listOf("a", "b"), browser.feed.rows.map { it.tid })
    }

    @Test fun explicitContinuationWinsAndEstimatedCountsAreNeverDisplayedAsReal() {
        val estimated = CommentFeed()
        estimated.append(CommentPage(List(30) { note("") }, 31, estimated = true))
        assertNull(estimated.total)
        assertTrue(estimated.more)
        estimated.append(CommentPage(emptyList(), 30, estimated = true))
        assertFalse(estimated.more)
        assertEquals(30, estimated.rows.size)
        val explicit = CommentFeed()
        explicit.append(CommentPage(listOf(note("1")), 1, hasMore = true))
        assertTrue(explicit.more)
        assertThrows(IllegalStateException::class.java) { explicit.append(CommentPage(emptyList(), 1, hasMore = true)) }
        assertEquals(1, explicit.page)
        explicit.append(CommentPage(listOf(note("2")), 50, hasMore = false))
        assertFalse(explicit.more)
        val missing = CommentFeed()
        missing.append(CommentPage(listOf(note("1")), 2))
        assertThrows(IllegalStateException::class.java) { missing.append(CommentPage(emptyList(), 2)) }
        assertEquals(1, missing.rows.size)
    }

    @Test fun aFullEstimatedPageAtTheLastKnownTotalDoesNotRequestAnExtraPage() {
        val feed = CommentFeed()
        feed.append(CommentPage(List(30) { note("a$it") }, 60))
        // The overlap reduces visible rows to 59 but the server has returned all 60 entries.
        val second = listOf(note("a29")) + List(29) { note("b$it") }
        feed.append(CommentPage(second, 61, estimated = true))
        assertEquals(60, feed.total)
        assertEquals(59, feed.rows.size)
        assertFalse(feed.more)
    }

    @Test fun aShortEstimatedPageCannotTruncateAnEarlierTotalButExplicitContinuationWins() {
        val feed = CommentFeed()
        feed.append(CommentPage(List(30) { note("a$it") }, 65))
        feed.append(CommentPage(List(15) { note("b$it") }, 45, estimated = true))
        assertTrue(feed.more)
        assertEquals(65, feed.total)
        assertThrows(IllegalStateException::class.java) {
            feed.append(CommentPage(emptyList(), 60, estimated = true))
        }
        assertEquals(2, feed.page)
        feed.append(CommentPage(listOf(note("more")), 61, estimated = true, hasMore = false))
        assertFalse(feed.more)
        val another = CommentFeed()
        another.append(CommentPage(List(30) { note("a$it") }, 31))
        another.append(CommentPage(listOf(note("b")), 32, estimated = true, hasMore = true))
        assertTrue(another.more)
        another.append(CommentPage(listOf(note("c")), 32))
        assertEquals(32, another.total)
        assertFalse(another.more)
    }

    @Test fun switchingFiltersAndClosingCancelLateRequestsWithoutReusingTheirState() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val browser = browser { query ->
            when (query.filter) {
                category -> {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    initial(note("late"))
                }
                word -> initial(note("active"))
                else -> initial(note("root"))
            }
        }
        browser.open(song)
        browser.settle()
        browser.select(category)
        withTimeout(5000L) { started.await() }
        val cancelled = browser.feed
        browser.select(word)
        browser.settle()
        release.complete(Unit)
        yield()
        assertTrue(cancelled.rows.isEmpty())
        assertFalse(cancelled.loading)
        assertEquals("active", browser.feed.rows.single().tid)
        browser.close()
        assertFalse(browser.visible)
        assertTrue(browser.words.isEmpty())
    }

    @Test fun closingOrSwitchingAccountWhileResolvingPreventsACommentQuery() = runBlocking {
        for (dismiss in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var current = true
            var requests = 0
            val browser = CommentBrowser(this, { current }, {
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                song
            }) { requests++; initial() }
            browser.open(song.copy(audioId = ""))
            withTimeout(5000L) { started.await() }
            if (dismiss) browser.close() else current = false
            release.complete(Unit)
            browser.settle()
            assertFalse(browser.visible)
            assertEquals(0, requests)
        }
    }

    @Test fun untrustedAddressesAndForeignFiltersNeverReachTheDialogOrTransport() = runBlocking {
        val link = "https://private.invalid/path?example=1"
        val words = listOf(link, "空\n行", "雨天", " 雨天 ", "www.example.invalid", "file:///path")
        var calls = 0
        val browser = browser {
            calls++
            CommentPage(listOf(note("t", text = "甲 $link 乙").copy(author = link, time = link)), 1,
                categories = listOf(option, option, option.copy(id = "-1"), option.copy(id = "8", title = link)),
                hotWords = words)
        }
        browser.open(song.copy(title = link))
        browser.settle()
        val row = browser.feed.rows.single()
        assertTrue(listOf(browser.title, row.author, row.time, row.content).none { it.contains("private") })
        assertTrue(row.content.startsWith("甲") && row.content.endsWith("乙"))
        assertEquals(listOf("雨天"), browser.words)
        assertEquals(listOf(option), browser.categories)
        browser.select(CommentFilter("7", "雨天"))
        browser.select(CommentFilter(word = link))
        browser.select(CommentFilter(category = "8"))
        assertEquals(1, calls)
        assertEquals(CommentFilter(), browser.filter)
    }

    @Test fun twoPanesCanPageIndependentlyAndReplaceOnlyTheSelectedThread() = runBlocking {
        val main = CompletableDeferred<Unit>()
        val replies = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val calls = mutableListOf<CommentQuery>()
        val browser = browser { q ->
            calls += q
            when {
                q.reply?.tid == "a" -> {
                    started.complete(Unit)
                    withContext(NonCancellable) { replies.await() }
                    initial(note("late"))
                }
                q.reply != null -> initial(note("b1"))
                q.page == 1 -> initial(note("a"), note("b")).copy(total = 3)
                else -> {
                    main.await()
                    initial(note("c")).copy(total = 3)
                }
            }
        }
        browser.open(song)
        browser.settle()
        val parent = browser.listing
        browser.replies(parent.rows[0], parent)
        withTimeout(5000L) { started.await() }
        val old = browser.feed
        browser.load(parent)
        browser.load(parent)
        assertTrue(parent.loading && old.loading)
        browser.replies(parent.rows[1], parent)
        browser.settle()
        val child = browser.feed
        assertEquals("b1", child.rows.single().tid)
        assertFalse(old.loading)
        assertTrue(parent.loading)
        browser.load(old)
        replies.complete(Unit)
        main.complete(Unit)
        withTimeout(5000L) { while (parent.loading) delay(1) }
        assertEquals(listOf("a", "b", "c"), parent.rows.map { it.tid })
        assertTrue(old.rows.isEmpty())
        assertSame(child, browser.feed)
        assertNull(browser.replyKey(child.rows.single()))
        browser.replies(child.rows.single(), parent)
        assertSame(child, browser.feed)
        browser.replies(parent.rows[1], parent)
        assertSame(parent, browser.feed)
        browser.replies(parent.rows[1], parent)
        assertSame(child, browser.feed)
        assertEquals(4, calls.size)
    }

    @Test fun changingTheFilterRetiresBothPanesAndStaleControls() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<CommentQuery>()
        val browser = browser { q ->
            calls += q
            when {
                q.filter == category -> initial(note("new"))
                q.reply == null && q.page == 1 -> initial(note("a")).copy(total = 3)
                else -> {
                    withContext(NonCancellable) { release.await() }
                    initial(note("stale"))
                }
            }
        }
        browser.open(song)
        browser.settle()
        val parent = browser.feed
        browser.load(parent)
        browser.replies(parent.rows.single(), parent)
        val child = browser.feed
        withTimeout(5000L) { while (calls.size < 3) yield() }
        browser.select(category, parent)
        browser.settle()
        release.complete(Unit)
        yield()
        browser.load(child)
        browser.load(parent)
        browser.select(word, parent)
        browser.replies(parent.rows.single(), parent)
        assertFalse(parent.loading || child.loading)
        assertEquals("a", parent.rows.single().tid)
        assertTrue(child.rows.isEmpty())
        assertEquals("new", browser.feed.rows.single().tid)
        assertEquals(category, browser.filter)
        assertEquals(4, calls.size)
    }

    @Test fun replyColumnsNeedEnoughSpaceForBothListsAtTheCurrentTypeScale() {
        assertTrue(canSplitComments(816f, 410f, 1f))
        assertFalse(canSplitComments(620f, 410f, 1f))
        assertFalse(canSplitComments(816f, 410f, 1.5f))
        assertFalse(canSplitComments(816f, 180f, 1f))
    }
}
