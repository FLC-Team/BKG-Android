package cn.flc.bk

import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class ListeningRanksTest {
    private data class Session(val name: String)

    private val owner = "fixture"
    private val login = Session("first")
    private val ranks = ListeningRanks(owner, login)
    private val week = ListeningPeriod.Week
    private val all = ListeningPeriod.All
    private val weekly = Results(listOf(Track("w", "周榜样本")), total = 1, page = 1)
    private val overall = Results(listOf(Track("a", "总榜样本")), total = 1, page = 1)
    private val weekPosition = SongBookmark("周", index = 2, offset = 18, anchor = "w")
    private val allPosition = SongBookmark("总", index = 2, offset = 6, anchor = "a")

    @Test fun bothPeriodsRetainTheirOwnSongsAndFilterUntilClosed() {
        assertEquals(week, ListeningPeriod.from("week"))
        assertEquals(all, ListeningPeriod.from("all"))
        assertNull(ListeningPeriod.from("unknown"))
        val initial = checkNotNull(ranks.switch(owner, login, week, all, weekly) { weekPosition })
        assertNull(initial.rows)
        assertNull(initial.position)
        val back = checkNotNull(ranks.switch(owner, login, all, week, overall) { allPosition })
        assertSame(weekly, back.rows)
        assertEquals(weekPosition, back.position)
        val refreshed = Results(page = 1)
        val again = checkNotNull(ranks.switch(owner, login, week, all, refreshed) { SongBookmark() })
        assertSame(overall, again.rows)
        assertEquals(allPosition, again.position)
        assertSame(refreshed, ranks.switch(owner, login, all, week, overall) { allPosition }?.rows)
        val reopened = ListeningRanks(owner, login)
        assertNull(reopened.switch(owner, login, all, week, overall) { allPosition }?.rows)
    }

    @Test fun anotherOwnerOrRecreatedLoginCannotReadOrReplaceAPeriod() {
        ranks.switch(owner, login, week, all, weekly) { weekPosition }
        assertNull(ranks.switch(owner, login, all, all, overall) { error("Already selected") })
        assertNull(ranks.switch("other", login, all, week, overall) { error("Wrong owner") })
        assertNull(ranks.switch(owner, login.copy(), all, week, overall) { error("Replaced login") })
        assertSame(weekly, ranks.switch(owner, login, all, week, overall) { allPosition }?.rows)
    }

    @Test fun interruptedOrFailedFirstReadIsNotACompletedEmptyList() {
        for (pending in listOf(Results(loading = true), Results(error = "读取失败"),
            Results(), Results(page = 1, loading = true), weekly.copy(total = 10))) {
            val visit = ListeningRanks(owner, login)
            visit.switch(owner, login, week, all, pending) { SongBookmark() }
            assertNull(visit.switch(owner, login, all, week, overall) { allPosition }?.rows)
        }
        // The existing detail restore path can still show and refresh these older rows.
        val failedRefresh = weekly.copy(error = "更新失败")
        ranks.switch(owner, login, week, all, failedRefresh) { weekPosition }
        assertSame(failedRefresh, ranks.switch(owner, login, all, week, overall) { allPosition }?.rows)
    }

    @Test fun nonPagedRankingUsesReturnedCountWithoutWeakeningOtherCollectionChecks() {
        val batch = Results(weekly.tracks + overall.tracks, total = 482, page = 1)
        val normal = Results().plusPage(batch)
        val rank = normal.listeningPage()
        assertFalse(rank.more)
        assertEquals(2, rank.total)
        assertEquals(batch.tracks, rank.tracks)
        assertTrue(normal.more)
        assertEquals(482, normal.total)
        assertFalse(Results(page = 1, estimated = true).listeningPage().estimated)
        for (invalid in listOf(batch.copy(total = 1), batch.copy(received = 3), batch.copy(page = 2),
            Results(page = 1, total = 7))) {
            assertTrue(runCatching { invalid.listeningPage() }.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test fun switchingDoesNotPushAPageOrReplaceAChildFromAStaleClick() {
        data class Page(val key: String)
        val trail = DetailTrail<Page> { it.key }
        val parent = Page("parent")
        val first = Page(week.id)
        val second = Page(all.id)
        val child = Page("album")
        trail.open(parent, linked = false)
        trail.open(first, linked = true)
        assertTrue(trail.replaceCurrent(first, second))
        assertFalse(trail.replaceCurrent(first, first))
        trail.open(child, linked = true)
        assertFalse(trail.replaceCurrent(second, first))
        assertSame(child, trail.current)
        trail.back()
        assertSame(second, trail.current)
        assertFalse(trail.replaceCurrent(second.copy(), first))
        trail.back()
        assertSame(parent, trail.current)
    }
}
