package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlayerLyricToolsTest {
    private val song = Track("a", "练习")
    private val frame = PlaybackState(listOf(song, song), 0, playbackTurn = 21)
    private var live: PlaybackState? = frame
    private val events = mutableListOf<String>()
    private val menu = PlayerMenu(PlayerMenuTarget(frame), true, null, { live },
        { fail("cycle") }, { fail("mode") }, null)
    private val actions = PlayerLyricTools(menu::current)
    private fun pane(id: String) = PlayerLyricTools.Pane(false) {
        events += "$id:${it.name}"
        true
    }

    @Test fun coverEditWaitsForTheVerifiedPaneOnlyOnceAndClosingTheOldPaneCannotDetachTheNewOne() {
        assertTrue(menu.open())
        val opening = checkNotNull(menu.token)
        repeat(2) {
            menu.tool(opening) {
                actions.edit(LyricEditor.TIMING, null, true) { events += "lyrics" }
            }
        }
        val release = actions.attach(PlayerLyricTools.Pane(false, null))
        assertEquals(listOf("lyrics"), events)
        val first = pane("one")
        live = frame.copy(positionMs = 9000)
        val detach = actions.attach(first)
        release()
        assertSame(first, actions.pane)
        val next = pane("two")
        actions.attach(next)
        detach()
        actions.edit(LyricEditor.SETTINGS, first, false) { fail("reveal") }
        actions.versions(first) { fail("stale version picker") }
        actions.edit(LyricEditor.SETTINGS, next, false) { fail("reveal") }
        actions.versions(next) { events += "versions" }
        assertEquals(listOf("lyrics", "one:TIMING", "two:SETTINGS", "versions"), events)
    }

    @Test fun aFailedLoadClosingThePageOrStartingAReplacementTurnCancelsDeferredEditing() {
        for (different in listOf(null, frame.copy(playbackTurn = 22), frame.copy(currentIndex = 1),
            frame.copy(pending = song), frame.copy(changingQuality = true), frame)) {
            live = frame
            val tools = PlayerLyricTools(menu::current)
            tools.edit(LyricEditor.SETTINGS, null, true) { events += "requested" }
            if (different == frame) tools.cancel() else live = different
            tools.attach(pane("late"))
            live = frame
            tools.attach(pane("retry"))
            assertEquals(listOf("requested"), events)
            events.clear()
        }
    }

    @Test fun aBusyDraftBlocksAllLyricCommandsAndAStaleMenuCannotSelectAnotherTool() {
        val busy = PlayerLyricTools.Pane(true, null)
        actions.attach(busy)
        actions.versions(busy) { fail("busy picker") }
        actions.edit(LyricEditor.SETTINGS, busy, true) { fail("busy cover") }
        val ready = pane("current")
        actions.attach(ready)
        assertTrue(menu.open())
        val old = checkNotNull(menu.token)
        menu.dismiss()
        assertTrue(menu.open())
        menu.tool(old) { fail("old activation") }
        val current = checkNotNull(menu.token)
        menu.tool(current) { actions.versions(ready) { events += "pick" } }
        menu.tool(current) { fail("duplicate activation") }
        assertEquals(listOf("pick"), events)
    }
}
