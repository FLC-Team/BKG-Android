package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlayerMenuTest {
    private val song = Track("a", "同名")
    private val other = Track("b", "同名")
    private val state = PlaybackState(listOf(song, song, other), 0, playbackTurn = 7L)
    private var live: PlaybackState? = state
    private val actions = mutableListOf<String>()
    private fun menu(frame: PlaybackState = state, liked: Boolean? = false, enabled: Boolean = true) =
        PlayerMenu(PlayerMenuTarget(frame), enabled, liked, { live }, { actions += "cycle" },
            { actions += it.label }, { track, old -> actions += "${track.id}:$old" })

    @Test fun transportAndTitleTakePriorityOverAddingControls() {
        // Device widths include the capsule's two margins and internal 8 + 5 dp padding.
        fun layout(width: Int, phone: Boolean = width < 600) =
            CapsuleLayout(width - 37f, 1f, true, favorite = true, phone = phone)
        for (width in 240 until 600) {
            assertFalse(layout(width).more)
            assertFalse(layout(width).next)
        }
        assertFalse(layout(334, phone = false).next)
        assertTrue(layout(335, phone = false).next)
        assertTrue(layout(360, phone = false).more)
        assertFalse(layout(360).heart)
        assertFalse(layout(392).heart)
        assertTrue(layout(428).heart)
        assertTrue(layout(700).previous)
        assertTrue(layout(700).heart)
        assertTrue(layout(720).mode)
        assertFalse(layout(240).unmute)
        assertFalse(layout(360).volume)
        assertTrue(layout(360).unmute)
        assertTrue(layout(840).volume)
        for (scale in listOf(1f, 1.3f, 2f)) for (width in 203..1200) {
            val layout = CapsuleLayout(width.toFloat(), scale, quality = true, favorite = true, phone = false)
            assertFalse(layout.more && layout.mode)
            assertTrue(!layout.heart || layout.mode || layout.more)
            val buttons = listOf(layout.heart, layout.mode, layout.mode, layout.more, layout.previous, layout.next,
                layout.search, layout.unmute)
            val badge = if (layout.previous) maxOf(68f, 32f + 46f * scale) else 0f
            assertTrue(width - 8 - 48 * (3 + buttons.count { it }) - badge >= 47f)
        }
    }

    @Test fun volumeReservesTheTitleAndNeverTakesASkipOrQueueSlot() {
        for (phone in listOf(true, false)) for (scale in listOf(1f, 1.8f, 2f)) {
            for (width in 203..1200) {
                val layout = CapsuleLayout(width.toFloat(), scale, true, favorite = true, phone = phone)
                if (!layout.unmute) continue
                val slots = listOf(layout.heart, layout.mode, layout.mode && !phone, layout.more, layout.search,
                    layout.previous, layout.next).count { it }
                val quality = if (layout.previous) maxOf(68f, 32f + 46f * scale) else 0f
                val title = width - 8 - 48 * (4 + slots) - quality
                assertTrue("width=$width font=$scale phone=$phone", title >= maxOf(68f, 56f * scale) - .1f)
                if (layout.volume) {
                    assertFalse(phone)
                    assertTrue(title >= (if (width >= 640) 202f else maxOf(86f, 76f * scale)) - .1f)
                }
            }
        }
    }

    @Test fun everyModeCanBeChosenWithoutCyclingAndThePopupCanOnlySubmitOnce() {
        val menu = menu()
        menu.cycle()
        for (mode in PlayMode.entries) {
            assertTrue(menu.open())
            val token = checkNotNull(menu.token)
            menu.cycle()
            menu.choose(token, mode)
            menu.choose(token, PlayMode.LOOP)
            menu.like(token)
        }
        assertEquals(listOf("cycle", "列表循环", "单曲循环", "随机播放"), actions)
    }

    @Test fun likedStateAndConfirmedOccurrenceAreCapturedRatherThanInferredFromTheTitle() {
        val menu = menu()
        live = state.copy(playing = true, positionMs = 700)
        assertTrue(menu.open())
        val old = checkNotNull(menu.token)
        menu.dismiss()
        assertTrue(menu.open())
        menu.like(old)
        val token = checkNotNull(menu.token)
        menu.like(token)
        menu.like(token)
        this.menu(liked = true).like()
        assertEquals(listOf("a:false", "a:true"), actions)
    }

    @Test fun oldAndUnconfirmedActionsAreRejectedEvenBeforeTheNextFrame() {
        val loading = menu(liked = null)
        assertFalse(loading.canFavorite)
        loading.like()
        for (frame in listOf(state.copy(playbackTurn = 0), state.copy(currentIndex = -1),
            state.copy(pending = song), state.copy(changingQuality = true), state.copy(failed = other),
            state.copy(queue = listOf(song.copy(id = "restricted:7"))))) {
            live = frame
            val target = menu(frame)
            assertFalse(target.canFavorite)
            target.like()
        }
        for (next in listOf(null, state.copy(playbackTurn = 8), state.copy(currentIndex = 1),
            state.copy(queue = listOf(other)), state.copy(pending = other), state.copy(failed = song),
            state.copy(changingQuality = true), state.copy(mode = PlayMode.SHUFFLE))) {
            live = state
            val menu = menu()
            assertTrue(menu.open())
            val token = checkNotNull(menu.token)
            live = next
            menu.choose(token, PlayMode.SINGLE)
            menu.like()
            menu.cycle()
            assertFalse(menu.open())
        }
        live = state
        val stale = menu()
        assertTrue(stale.open())
        val token = checkNotNull(stale.token)
        stale.retire()
        stale.choose(token, PlayMode.SINGLE)
        stale.like()
        assertFalse(stale.open())
        assertFalse(menu(enabled = false).open())
        assertTrue(actions.isEmpty())
    }
}
