package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlayerTitleSearchTest {
    private val song = Track("kg:fixture", "  同名作品  ", artist = "甲", album = "乙")
    private val state = PlaybackState(listOf(song, song), 0, playbackTurn = 9)
    private var live: PlaybackState? = state
    private val searches = mutableListOf<String>()
    private val submit: (String) -> Unit = { searches += it }

    private fun menu(frame: PlaybackState = state, enabled: Boolean = true) =
        PlayerMenu(PlayerMenuTarget(frame), enabled, null, { live },
            { fail("Unexpected cycle") }, { fail("Unexpected mode") }, null)

    @Test fun onlyTheConfirmedTitleIsSubmittedAndProgressDoesNotInvalidateTheMenu() {
        val menu = menu()
        assertTrue(menu.canSearch)
        assertTrue(menu.findTitle(null, submit))
        assertTrue(menu.open())
        val old = checkNotNull(menu.token)
        menu.dismiss()
        assertTrue(menu.open())
        val current = checkNotNull(menu.token)
        assertFalse(menu.findTitle(old, submit))
        assertFalse(menu.findTitle(null, submit))
        live = state.copy(playing = true, positionMs = 1900)
        assertTrue(menu.findTitle(current, submit))
        assertNull(menu.token)
        assertFalse(menu.findTitle(current, submit))
        assertEquals(listOf("同名作品", "同名作品"), searches)
    }

    @Test fun ordinaryLocalMetadataIsAllowedButPrivateSourcesAndOversizedQueriesNeverEscape() {
        val uri = "content://media/external/audio/media/3"
        val local = Track("local:$uri", "合成样本", uri = uri)
        val localState = state.copy(queue = listOf(local))
        live = localState
        assertTrue(menu(localState).findTitle(null, submit))
        for (blocked in listOf(
            local.copy(title = "目录/未公开"), local.copy(title = "content://provider/private"),
            local.copy(title = "文件名.wav"), local.copy(uri = "https://invalid.example/file"),
            song.copy(id = "cloud:3"), song.copy(cloudName = "样本"),
            song.copy(id = "restricted:3"), song.copy(uri = uri),
            song.copy(title = "token:synthetic"), song.copy(title = "https://invalid.example/private"),
            song.copy(title = "字".repeat(257)), song.copy(title = " ")
        )) {
            val frame = state.copy(queue = listOf(blocked))
            live = frame
            val menu = menu(frame)
            assertFalse(blocked.title, menu.canSearch)
            assertFalse(menu.findTitle(null, submit))
        }
        assertEquals(listOf("合成样本"), searches)
    }

    @Test fun noDispatchFromPendingFailedOrStaleTargetsEvenWithIdenticalTitles() {
        val candidate = song.copy(id = "kg:next")
        for (frame in listOf(state.copy(playbackTurn = 0), state.copy(currentIndex = -1),
            state.copy(pending = candidate), state.copy(failed = candidate), state.copy(changingQuality = true))) {
            live = frame
            val menu = menu(frame)
            assertFalse(menu.canSearch)
            assertFalse(menu.findTitle(null, submit))
        }
        for (later in listOf(null, state.copy(currentIndex = 1), state.copy(playbackTurn = 10),
            state.copy(queue = listOf(candidate)), state.copy(pending = candidate), state.copy(failed = song),
            state.copy(changingQuality = true), state.copy(mode = PlayMode.SINGLE))) {
            live = state
            val menu = menu()
            assertTrue(menu.open())
            val token = checkNotNull(menu.token)
            live = later
            assertFalse(menu.findTitle(token, submit))
            assertFalse(menu.findTitle(null, submit))
        }
        live = state
        val retired = menu()
        retired.retire()
        assertFalse(retired.findTitle(null, submit))
        assertFalse(menu(enabled = false).findTitle(null, submit))
        assertTrue(searches.isEmpty())
    }

    @Test fun capsulePreservesTitleAndTransportBeforeShowingADedicatedSearchButton() {
        for (scale in listOf(1f, 1.8f, 2f)) {
            for (quality in listOf(true, false)) for (favorite in listOf(true, false)) {
                for (width in 203..1100) {
                    val layout = CapsuleLayout(width.toFloat(), scale, quality, favorite, phone = false)
                    if (!layout.search) continue
                    assertTrue(layout.mode)
                    val slots = 6 + listOf(layout.previous, layout.next, layout.heart).count { it }
                    val badge = if (layout.previous && quality) maxOf(68f, 32f + 46f * scale) else 0f
                    val title = if (width >= 640) 202f else maxOf(86f, 76f * scale)
                    assertTrue(width - 8 - 48 * slots - badge >= title - .01f)
                }
            }
        }
    }
}
