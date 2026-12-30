package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.ApiException
import uniffi.bk_core.CollectionInfo

class DiscoveryReconnectTest {
    private fun card(id: String) = CollectionInfo(id, "样例 $id", "")
    private suspend fun drain() { repeat(6) { yield() } }

    @Test fun onlyVisibleRegionResumesItsFailedPageWhileCoveredPagesWait() = runBlocking {
        lateinit var browser: Discovery
        val calls = mutableListOf<String>()
        val reads = ReconnectReads(this, { true }) { browser.retryInterrupted() }
        browser = Discovery(this, { error("No playlist request") }, reads) { _, region, n ->
            calls += "$region.$n"
            Results(cards = listOf(card("$region-$n")), total = 2, page = n)
        }
        reads.observe(true)
        browser.select(Kind.ALBUM, "eur")
        browser.pageVisibility(browser.current)
        drain()
        val europe = browser.current
        europe.offset = 71
        reads.observe(false)
        europe.moreOrRetry()
        drain()
        assertNotNull(europe.data.error)
        assertEquals(1, europe.data.count)
        browser.select(Kind.ALBUM, "kor")
        browser.pageVisibility(browser.current)
        drain()
        browser.pageVisibility(null)
        reads.observe(true)
        browser.retryInterrupted()
        drain()
        assertEquals(listOf("eur.1"), calls)
        browser.pageVisibility(browser.current)
        browser.retryInterrupted()
        drain()
        assertEquals(listOf("eur.1", "kor.1"), calls)
        assertEquals("kor-1", browser.current.data.cards.single().id)
        browser.select(Kind.ALBUM, "eur")
        browser.pageVisibility(browser.current)
        drain()
        reads.observe(false)
        reads.observe(true)
        browser.retryInterrupted()
        drain()
        assertSame(europe, browser.current)
        assertEquals(listOf("eur.1", "kor.1", "eur.2"), calls)
        assertEquals(listOf("eur-1", "eur-2"), europe.data.cards.map { it.id })
        assertEquals(71, europe.offset)
        assertFalse(europe.data.more)
    }

    @Test fun offlineTagsAndPlaylistRecoverIndependentlyWithoutRefetchingAnEmptySuccess() = runBlocking {
        lateinit var browser: Discovery
        var tags = 0
        var calls = 0
        val reads = ReconnectReads(this, { true }) { browser.retryInterrupted() }
        browser = Discovery(this, {
            if (++tags == 1) throw IllegalStateException("网络", ApiException.Timeout())
            listOf(card("4"))
        }, reads) { kind, tag, n ->
            assertEquals(Kind.PLAYLIST, kind)
            assertEquals("0", tag)
            calls++
            Results(page = n)
        }
        reads.observe(false)
        browser.select(Kind.PLAYLIST)
        browser.pageVisibility(browser.current)
        drain()
        assertTrue(browser.tagError)
        assertNotNull(browser.current.data.error)
        assertEquals(0, tags + calls)
        reads.observe(true)
        browser.retryInterrupted()
        drain()
        assertTrue(browser.tagError)
        assertNull(browser.current.data.error)
        assertEquals(1, browser.current.data.page)
        assertEquals(1, tags)
        assertEquals(1, calls)
        reads.observe(false)
        reads.observe(true)
        drain()
        assertFalse(browser.tagError)
        assertEquals(listOf("0", "4"), browser.tags.map { it.id })
        assertEquals(2, tags)
        assertEquals(1, calls)
    }

    @Test fun refreshRetriesPageOneEvenOnLateFailureAndNeverRetriesRejection() = runBlocking {
        lateinit var browser: Discovery
        val calls = mutableListOf<Int>()
        val delayed = CompletableDeferred<Unit>()
        val reads = ReconnectReads(this, { true }) { browser.retryInterrupted() }
        browser = Discovery(this, { emptyList() }, reads) { _, _, n ->
            calls += n
            if (calls.size == 3) {
                delayed.await()
                throw IllegalStateException("断网", ApiException.Network())
            }
            if (calls.size == 4) throw IllegalStateException("无权", ApiException.Denied())
            Results(tracks = listOf(Track("id-$n", "条目 $n")), total = 3, page = n)
        }
        reads.observe(true)
        browser.select(Kind.SONG)
        browser.pageVisibility(browser.current)
        drain()
        browser.current.moreOrRetry()
        drain()
        browser.refresh()
        drain()
        reads.observe(false)
        reads.observe(true)
        delayed.complete(Unit)
        drain()
        assertEquals("无权", browser.current.data.error)
        assertEquals(2, browser.current.data.page)
        reads.observe(false)
        reads.observe(true)
        browser.retryInterrupted()
        drain()
        assertEquals(listOf(1, 2, 1, 1), calls)
        assertEquals(2, browser.current.data.count)
    }

    @Test fun logoutBetweenNetworkCallbackAndRetryInvalidatesThePage() = runBlocking {
        lateinit var browser: Discovery
        var current = true
        var requests = 0
        val reads = ReconnectReads(this, { current }) { browser.retryInterrupted() }
        browser = Discovery(this, { emptyList() }, reads) { _, _, n ->
            requests++
            Results(page = n)
        }
        reads.observe(false)
        browser.select(Kind.SONG)
        browser.pageVisibility(browser.current)
        drain()
        reads.observe(true)
        current = false
        browser.retryInterrupted()
        drain()
        assertEquals(0, requests)
        assertNotNull(browser.current.data.error)
    }
}
