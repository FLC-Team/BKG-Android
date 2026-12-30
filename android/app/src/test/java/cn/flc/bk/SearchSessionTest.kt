package cn.flc.bk

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.CollectionInfo

/** Fake pages and suspended transports, with no client, IME, database or network dependency. */
class SearchSessionTest {
    private val recorded = mutableListOf<String>()
    private val requests = mutableListOf<Triple<String, Kind, Int>>()
    private var active = true

    @Test fun typedAndSuggestedQueriesRestoreThePreviousCommittedCategoryButRefreshDoesNotPush() = runBlocking {
        val visits = BrowseHistory<String>({ it }) { search() }
        var leaves = 0
        fun submit(word: String? = null) = visits.submit(word, emptyList()) { leaves++ }
        visits.search.edit(TextFieldValue("甲"))
        assertTrue(submit())
        visits.search.select(Kind.PLAYLIST)
        yield()
        visits.search.edit(TextFieldValue("乙"))
        visits.search.select(Kind.ARTIST)
        assertTrue(submit())
        assertEquals(Kind.ARTIST, visits.search.kind)
        assertTrue(submit("乙"))
        assertTrue(submit("建议词"))
        assertEquals(2, leaves)
        assertTrue(visits.back())
        assertEquals("乙", visits.search.draft.text)
        assertTrue(visits.back())
        assertTrue(visits.search.showingResults)
        assertEquals(Kind.PLAYLIST, visits.search.kind)
        assertEquals("甲", visits.search.draft.text)
        assertEquals(1, visits.search.result.page)
        assertFalse(visits.back())
        assertEquals(listOf("甲", "乙", "乙", "建议词"), recorded)
    }


    @Test fun titleLookupReturnsToDetailThenTheOriginalResultWindowWithoutResubmitting() = runBlocking {
        val visits = BrowseHistory<String>({ it }) { search() }
        val first = visits.search
        first.submit("甲", Kind.PLAYLIST)
        yield()
        first.load()
        yield()
        val positions = listOf(SourceLocation(28, 9, 3))
        visits.trail.open("artist", false)
        visits.trail.open("playlist", true)
        assertEquals(1, visits.navigationDepth)
        visits.enter(true, positions)
        assertEquals(3, visits.navigationDepth)
        assertNull(visits.trail.current)
        visits.search.submit("乙")
        yield()
        assertEquals(Kind.SONG, visits.search.kind)
        assertTrue(visits.back())
        assertEquals("playlist", visits.trail.current)
        assertEquals(1, visits.navigationDepth)
        visits.trail.back()
        assertEquals("artist", visits.trail.current)
        assertEquals(0, visits.navigationDepth)
        visits.trail.back()
        assertSame(first, visits.search)
        assertEquals(positions, first.positions)
        assertEquals(Kind.PLAYLIST, first.kind)
        assertEquals(2, first.result.page)
        assertEquals("甲", first.draft.text)
        assertEquals(listOf("甲", "乙"), recorded)
        assertEquals(3, requests.size)
        assertFalse(visits.back())
    }

    @Test fun nestedLookupsRespectDeletionAndLeavingTheSectionDropsOrigins() = runBlocking {
        val visits = BrowseHistory<String>({ it }) { search() }
        visits.trail.open("root", false)
        visits.trail.open("deleted", true)
        visits.enter(false, emptyList())
        visits.search.edit(TextFieldValue("草稿"))
        visits.enter(true, emptyList())
        val hidden = mutableListOf<String>()
        visits.forEachHidden { hidden += it }
        assertEquals(listOf("root", "deleted"), hidden)
        visits.removeHidden { it == "deleted" }
        assertTrue(visits.back())
        assertEquals("草稿", visits.search.draft.text)
        assertFalse(visits.back())
        assertEquals("root", visits.trail.current)
        visits.enter(false, emptyList())
        visits.clearOrigins()
        assertFalse(visits.back())
        assertNull(visits.trail.current)
    }

    private fun CoroutineScope.search(
        hot: suspend () -> List<String> = { listOf("热搜") },
        default: suspend () -> String = { "默认" },
        hints: suspend (String) -> List<String> = { listOf(it) },
        debounce: Long = 0L,
        load: suspend (String, Kind, Int) -> Results = { _, type, page -> batch(type, page) }
    ) = SearchSession(this, { active }, { recorded += it }, { query, type, page ->
        requests.add(Triple(query, type, page))
        load(query, type, page)
    }, hot, default, hints, debounce)

    private fun batch(kind: Kind, page: Int, ids: List<String> = listOf("item$page"), total: Int = 2,
                      estimate: Boolean = false, raw: Int = ids.size): Results {
        val songs = kind == Kind.SONG || kind == Kind.LYRICS
        return Results(
            tracks = if (songs) ids.map { Track(it, it) } else emptyList(),
            cards = if (songs) emptyList() else ids.map { CollectionInfo(it, it, "") },
            page = page, total = total, received = raw, estimated = estimate
        )
    }

    @Test fun captionsStayOnVisibleOccurrencesAcrossMixedPagesAndRejectMalformedVectors() {
        val kind = Kind.ALBUM
        val a = SearchWindow().append(kind, batch(kind, 1, listOf("1"), 90, raw = 50))
        val b = batch(kind, 2, listOf("2", "2", "3"), 90).copy(
            searchCaptions = listOf("署名甲", "署名乙", "token=private"))
        val combined = a.append(kind, b).append(kind, batch(kind, 3, listOf("4"), 90))
        assertEquals(listOf("", "署名甲", "署名乙", "", ""), combined.data.searchCaptions)
        assertEquals(54, combined.data.received)
        assertThrows(IllegalStateException::class.java) {
            a.append(kind, b.copy(searchCaptions = listOf("缺少两行")))
        }
    }

    @Test fun refreshAndKeywordReplacementNeverCarryOldHints() = runBlocking {
        var tag = "甲"
        val state = search { _, type, page ->
            if (tag == "失败") error("模拟故障")
            batch(type, page).copy(searchCaptions = listOf(tag))
        }
        state.submit("关键词", Kind.LYRICS)
        yield()
        tag = "失败"
        state.refresh()
        yield()
        assertEquals(listOf("甲"), state.result.searchCaptions)
        tag = "乙"
        state.load()
        yield()
        assertEquals(listOf("乙"), state.result.searchCaptions)
        state.submit("新词", Kind.LYRICS)
        assertTrue(state.result.searchCaptions.isEmpty())
        yield()
    }

    @Test fun fiveIndependentPagesRestoreInOriginalOrderAndRejectOtherKinds() = runBlocking {
        val state = search()
        assertTrue(state.submit("  测试  "))
        for (kind in searchKinds) {
            state.select(kind)
            yield()
            assertEquals(kind, state.kind)
            assertEquals(1, state.result.page)
            state.load()
            state.load()
            yield()
            assertEquals(2, state.result.page)
            assertEquals(2, state.result.count)
            assertFalse(state.result.more)
            assertEquals(kind in listOf(Kind.SONG, Kind.LYRICS), state.result.tracks.isNotEmpty())
        }
        for (kind in searchKinds.reversed()) {
            state.select(kind)
            assertEquals(2, state.result.page)
        }
        state.select(Kind.CLOUD)
        assertEquals(Kind.SONG, state.kind)
        assertFalse(state.submit("不应发送", Kind.USER))
        assertEquals(listOf("测试"), recorded)
        assertEquals(searchKinds.flatMap { listOf(Triple("测试", it, 1), Triple("测试", it, 2)) }, requests)
    }

    @Test fun duplicateRowsSurviveButRepeatingAnyWholePageFailsWithoutReplacingGoodData() {
        val first = batch(Kind.LYRICS, 1, listOf("a", "a", "b"), 9)
        val second = batch(Kind.LYRICS, 2, listOf("b", "c", "d"), 9)
        val saved = SearchWindow().append(Kind.LYRICS, first).append(Kind.LYRICS, second)
        assertEquals(listOf("a", "a", "b", "b", "c", "d"), saved.data.tracks.map { it.id })
        assertThrows(IllegalStateException::class.java) { saved.append(Kind.LYRICS, first.copy(page = 3)) }
        assertThrows(IllegalStateException::class.java) { saved.append(Kind.LYRICS, batch(Kind.LYRICS, 4)) }
        assertThrows(IllegalStateException::class.java) { saved.append(Kind.LYRICS, Results(page = 3)) }
        assertThrows(IllegalStateException::class.java) { saved.append(Kind.LYRICS, batch(Kind.ALBUM, 3)) }
        assertEquals(2, saved.data.page)
    }

    @Test fun filteredCardsUseRawProgressAndEarlierConfirmedTotalAcrossMissingCounts() {
        val type = Kind.PLAYLIST
        val first = SearchWindow().append(type, batch(type, 1, listOf("a", "b"), 100, raw = 50))
        val end = first.append(type, batch(type, 2, listOf("c"), 101, estimate = true, raw = 50))
        assertEquals(100, end.data.received)
        assertEquals(3, end.data.count)
        assertEquals(100, end.data.total)
        assertFalse(end.data.more)
        assertFalse(end.data.estimated)
        val short = first.append(type, batch(type, 2, listOf("d"), 54, estimate = true, raw = 4))
        assertTrue(short.data.more)
        assertThrows(IllegalStateException::class.java) { first.append(type, Results(page = 2, estimated = true, total = 50)) }
        assertThrows(IllegalStateException::class.java) { first.append(type, Results(page = 2, received = 1)) }
    }

    @Test fun aFullEstimatedPagePermitsOneEmptyTailButNotAnEmptyMiddlePage() {
        val first = SearchWindow().append(Kind.ARTIST, batch(Kind.ARTIST, 1, listOf("a"), 51, true, 50))
        assertTrue(first.data.more)
        assertTrue(first.data.estimated)
        val last = first.append(Kind.ARTIST, Results(page = 2, total = 50, estimated = true))
        assertEquals(1, last.data.count)
        assertFalse(last.data.more)
        assertThrows(IllegalStateException::class.java) { first.append(Kind.ARTIST, Results(page = 2, total = 60)) }
        val empty = SearchWindow().append(Kind.ALBUM, Results(page = 1))
        assertEquals(0, empty.data.count)
        assertFalse(empty.data.more)
    }

    @Test fun failedAppendStaysRetryableInItsOwnTabAndDoubleClicksDoNotSkipPages() = runBlocking {
        var attempts = 0
        val state = search { _, type, page ->
            if (page == 2 && ++attempts == 1) error("暂时没有网络")
            batch(type, page)
        }
        state.submit("测试")
        yield()
        state.load()
        state.load()
        yield()
        assertEquals("暂时没有网络", state.result.error)
        assertEquals(1, state.result.count)
        state.select(Kind.ARTIST)
        yield()
        assertNull(state.result.error)
        state.select(Kind.SONG)
        assertEquals(1, state.result.page)
        state.load()
        yield()
        assertNull(state.result.error)
        assertEquals(2, state.result.count)
        assertEquals(listOf(1, 2, 1, 2), requests.map { it.third })
    }

    @Test fun aManualRefreshReplacesOnlyTheChosenTabAndRestartsItsPageFingerprints() = runBlocking {
        val state = search()
        state.submit("测试")
        for (kind in searchKinds) {
            state.select(kind)
            yield()
            state.load()
            yield()
            assertEquals(2, state.result.page)
        }
        state.select(Kind.ALBUM)
        state.refresh()
        state.refresh()
        state.load()
        assertTrue(state.result.loading)
        assertEquals(2, state.result.count)
        state.select(Kind.LYRICS)
        yield()
        assertNull(state.scrollRequest)
        state.detach()
        state.attach()
        for (kind in searchKinds.filterNot { it == Kind.ALBUM }) {
            state.select(kind)
            assertEquals(2, state.result.page)
            assertNull(state.scrollRequest)
        }
        state.select(Kind.ALBUM)
        assertEquals(1, state.result.page)
        val first = checkNotNull(state.scrollRequest)
        state.refresh()
        yield()
        val second = checkNotNull(state.scrollRequest)
        state.consumedScroll(Kind.ALBUM, first)
        assertEquals(second, state.scrollRequest)
        state.consumedScroll(Kind.ALBUM, second)
        assertNull(state.scrollRequest)
        state.load()
        yield()
        assertEquals(2, state.result.count)
        assertNull(state.result.error)
        assertEquals(listOf(1, 2, 1, 1, 2), requests.filter { it.second == Kind.ALBUM }.map { it.third })
        assertEquals(listOf("测试"), recorded)
    }

    @Test fun refreshFailureKeepsTheCompletedListAndRetryReadsPageOne() = runBlocking {
        var firstPages = 0
        val state = search { _, kind, page ->
            if (page == 1 && ++firstPages == 2) error("刷新中断")
            if (firstPages == 3) batch(kind, page, listOf("fresh"), total = 1) else batch(kind, page)
        }
        state.submit("测试")
        yield()
        state.load()
        yield()
        val saved = state.result
        state.refresh()
        yield()
        assertEquals(saved.copy(error = "刷新中断"), state.result)
        assertTrue(state.refreshRequest)
        assertNull(state.scrollRequest)
        state.load()
        yield()
        assertEquals(listOf(1, 2, 1, 1), requests.map { it.third })
        assertEquals("fresh", state.result.tracks.single().id)
        assertFalse(state.refreshRequest)
        assertFalse(state.result.more)
        assertNull(state.result.error)
        assertNotNull(state.scrollRequest)
    }

    @Test fun aSuccessfulEmptyResultCanBeRefreshedAndCannotDisplaceANewQuery() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        var reads = 0
        val state = search { term, kind, page ->
            when (++reads) {
                1 -> Results(page = page)
                2 -> withContext(NonCancellable) { finish.await(); batch(kind, page, listOf(term)) }
                else -> batch(kind, page, listOf(term))
            }
        }
        state.submit("旧")
        yield()
        state.load()
        assertEquals(0, state.result.count)
        state.refresh()
        yield()
        assertEquals(2, reads)
        state.submit("新")
        yield()
        finish.complete(Unit)
        yield()
        assertEquals("新", state.result.tracks.single().id)
        assertNull(state.scrollRequest)
        assertEquals(listOf("旧", "新"), recorded)
    }

    @Test fun refreshIgnoresEditsAndComposingOrRetiredSessions() = runBlocking {
        val state = search()
        state.submit("词")
        yield()
        state.edit(TextFieldValue("词", TextRange(1), TextRange(0, 1)))
        state.refresh()
        state.detach()
        state.attach()
        state.refresh()
        state.edit(TextFieldValue("草稿"))
        state.refresh()
        state.edit(TextFieldValue("词"))
        active = false
        state.refresh()
        yield()
        assertEquals(1, requests.size)
        assertFalse(state.result.loading)
    }

    @Test fun chineseCompositionDoesNotSuggestSubmitOrRememberAnIntermediateSpelling() = runBlocking {
        val words = mutableListOf<String>()
        val state = search(hints = { words.add(it); listOf(it) })
        state.attach()
        yield()
        val composing = TextFieldValue("yutian", TextRange(6), TextRange(0, 6))
        state.edit(composing)
        assertFalse(state.confirm())
        state.select(Kind.LYRICS)
        yield()
        assertEquals(composing, state.draft)
        assertTrue(words.isEmpty())
        assertTrue(recorded.isEmpty())
        assertTrue(requests.isEmpty())
        state.edit(TextFieldValue("雨天", TextRange(2)))
        yield()
        state.edit(TextFieldValue("雨天", TextRange(1)))
        yield()
        assertEquals(listOf("雨天"), words)
        assertTrue(state.confirm())
        yield()
        assertEquals(listOf("雨天"), recorded)
        assertEquals(Triple("雨天", Kind.LYRICS, 1), requests.single())
    }

    @Test fun leavingDuringCompositionKeepsTheDraftWithoutSubmittingItOnRecreation() = runBlocking {
        val state = search()
        state.attach()
        state.edit(TextFieldValue("pin", TextRange(2), TextRange(0, 3)))
        state.detach()
        state.attach()
        yield()
        assertTrue(state.pendingComposition)
        assertEquals("pin", state.draft.text)
        assertEquals(TextRange(2), state.draft.selection)
        assertNull(state.draft.composition)
        assertTrue(state.hints.options.isEmpty())
        state.edit(TextFieldValue("拼音"))
        yield()
        assertEquals(listOf("拼音"), state.hints.options)
        assertFalse(state.pendingComposition)
        assertTrue(recorded.isEmpty())
    }

    @Test fun hotAndDefaultStayIndependentAndOnlyExplicitSubmissionWritesHistory() = runBlocking {
        var defaults = 0
        val state = search(hot = { error("unavailable") }, default = { defaults++; " 默认词 " })
        state.attach()
        yield()
        assertTrue(state.trending.failed)
        assertEquals("默认词", state.defaultWord)
        state.detach()
        state.attach()
        yield()
        assertEquals(1, defaults)
        assertTrue(recorded.isEmpty())
        assertTrue(state.confirm())
        yield()
        assertEquals(listOf("默认词"), recorded)
        assertEquals("默认词", requests.single().first)
        assertTrue(state.confirm())
        assertEquals(2, recorded.size)
        assertEquals(1, requests.size)
    }

    @Test fun retryOnlyTheFailedHintAndDoNotRestartAnIdenticalPendingRead() = runBlocking {
        var defaults = 0
        var hot = 0
        val ready = CompletableDeferred<Unit>()
        val state = search(hot = {
            if (++hot == 1) error("unavailable")
            listOf("热搜")
        }, default = {
            if (++defaults == 1) error("unavailable")
            ready.await()
            "缺省"
        })
        state.attach()
        yield()
        assertTrue(state.fallback.failed && state.trending.failed)
        state.retryDefault()
        state.retryDefault()
        yield()
        assertEquals(1, hot)
        assertEquals(2, defaults)
        state.updateHints(retry = true)
        state.edit(TextFieldValue(" "))
        yield()
        ready.complete(Unit)
        yield()
        assertEquals(2, defaults)
        assertEquals(2, hot)
        assertEquals(listOf("热搜"), state.trending.options)
        assertEquals("缺省", state.defaultWord)
        assertTrue(recorded.isEmpty())
        assertTrue(requests.isEmpty())
    }

    @Test fun changingDraftAndTabsCannotRequestAnOldKeywordAndRestoringATermReusesItsResults() = runBlocking {
        val state = search(default = { error("offline") })
        state.attach()
        yield()
        assertFalse(state.confirm())
        assertEquals(listOf("热搜"), state.trending.options)
        state.submit("甲")
        yield()
        state.edit(TextFieldValue("乙"))
        state.select(Kind.ALBUM)
        yield()
        assertEquals(1, requests.size)
        assertEquals(listOf("乙"), state.hints.options)
        state.edit(TextFieldValue("甲"))
        yield()
        assertEquals(Triple("甲", Kind.ALBUM, 1), requests.last())
        state.select(Kind.SONG)
        yield()
        assertEquals(2, requests.size)
        assertEquals(1, state.result.page)
        assertEquals(listOf("甲"), recorded)
    }

    @Test fun aLateSuggestionAfterAnotherDraftCannotDisplaceANewerAnswer() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val state = search(hints = {
            if (it == "甲") {
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
            listOf(it, " $it ", "", "补充")
        })
        state.attach()
        state.edit(TextFieldValue("甲"))
        withTimeout(5000) { started.await() }
        state.edit(TextFieldValue("乙"))
        yield()
        release.complete(Unit)
        yield()
        assertEquals(listOf("乙", "补充"), state.hints.options)
        assertFalse(state.hints.loading)
        assertTrue(recorded.isEmpty())
    }

    @Test fun obsoleteResultsAndAccountChangesCannotReplaceTheCurrentPage() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val state = search { term, type, page ->
            if (term == "A") withContext(NonCancellable) { release.await() }
            batch(type, page, listOf(term))
        }
        state.submit("A")
        yield()
        state.submit("B")
        yield()
        release.complete(Unit)
        yield()
        assertEquals("B", state.result.tracks.single().id)
        active = false
        assertFalse(state.submit("C"))
        assertEquals("B", state.submitted)
        assertEquals(listOf("A", "B"), recorded)
    }

    @Test fun suggestionFailuresRetryAndAnAlreadyLoadedHintSurvivesLeavingThePage() = runBlocking {
        var calls = 0
        val state = search(hints = {
            if (++calls == 1) error("暂不可用")
            listOf(it)
        })
        state.edit(TextFieldValue("星"))
        state.attach()
        yield()
        assertTrue(state.hints.failed)
        state.updateHints(retry = true)
        yield()
        assertEquals(listOf("星"), state.hints.options)
        assertFalse(state.hints.failed)
        state.detach()
        state.attach()
        yield()
        assertEquals(2, calls)
        assertEquals(listOf("星"), state.displayedHints)
        state.detach()
        state.edit(TextFieldValue("月"))
        assertTrue(state.displayedHints.isEmpty())
        state.attach()
        yield()
        assertEquals(listOf("月"), state.displayedHints)
    }

    @Test fun longPastedDraftIsNotTruncatedOrSentAndSupplementaryCharactersCountOnce() = runBlocking {
        val state = search()
        val input = "🌙".repeat(256)
        state.edit(TextFieldValue(input + "歌"))
        assertTrue(state.tooLong)
        assertFalse(state.confirm())
        assertEquals(input + "歌", state.draft.text)
        assertTrue(recorded.isEmpty())
        state.edit(TextFieldValue(input))
        assertFalse(state.tooLong)
        assertTrue(state.confirm())
        assertEquals(input, recorded.single())
    }
}
