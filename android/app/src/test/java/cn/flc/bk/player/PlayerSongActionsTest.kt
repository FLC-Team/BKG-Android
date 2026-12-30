package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlayerSongActionsTest {
    private val hash = "a".repeat(32)
    private val song = Track("kg:$hash:8:16:entry:90", "合成样本", hash = hash,
        audioId = "8", albumId = "16", fileId = "90")
    private val duplicate = song.copy(id = "kg:$hash:8:16:entry:91", fileId = "91")
    private val state = PlaybackState(listOf(song, duplicate), 0, playbackTurn = 23L)
    private var live: PlaybackState? = state
    private val calls = mutableListOf<Pair<PlayerSongAction, Track>>()
    private val actions = PlayerSongActions(
        onDetails = { calls += PlayerSongAction.Details to it },
        onShare = { calls += PlayerSongAction.Share to it },
        onAdd = { calls += PlayerSongAction.AddToPlaylist to it }
    )

    private fun menu(frame: PlaybackState = state, enabled: Boolean = true) =
        PlayerMenu(PlayerMenuTarget(frame), enabled, null, { live },
            { fail("Unexpected playback command") }, { fail("Unexpected mode change") }, null)

    @Test fun exactOccurrenceCanBeUsedOnceDespitePlaybackProgress() {
        for (action in PlayerSongAction.entries) {
            val frame = state.copy(currentIndex = 1)
            live = frame
            val menu = menu(frame)
            assertTrue(menu.open())
            val token = checkNotNull(menu.token)
            val run = checkNotNull(actions.command(menu, token, action) { true })
            live = frame.copy(positionMs = 1400, playing = true)
            run()
            run()
            assertNull(menu.token)
            assertSame(duplicate, calls.last().second)
        }
        assertEquals(PlayerSongAction.entries.map { it to duplicate }, calls)
    }

    @Test fun privateLabelsNeverEscapeAndOnlyPublicCatalogueTracksCanBeAdded() {
        val uri = "content://media/external/audio/media/2"
        val local = Track("local:$uri", "合成样本", uri = uri)
        val details = listOf(PlayerSongAction.Details)
        val publicInfo = details + PlayerSongAction.Share
        val readOnly = PlayerSongActions(onDetails = {}, onShare = {})
        fun options(track: Track, hooks: PlayerSongActions = actions): List<PlayerSongAction> {
            val frame = state.copy(queue = listOf(track))
            live = frame
            val menu = menu(frame)
            assertTrue(menu.open())
            return PlayerSongAction.entries.filter {
                hooks.command(menu, checkNotNull(menu.token), it) { true } != null
            }
        }
        assertEquals(publicInfo, options(song, readOnly))
        assertEquals(publicInfo, options(local))
        assertEquals(details, options(local.copy(title = "/storage/fixture.wav")))
        assertEquals(details, options(Track("cloud:fixture:3", "合成样本", cloudAudioId = "3")))
        assertEquals(details, options(song.copy(cloudName = "私有样本")))
        assertEquals(publicInfo, options(song.copy(audioId = "9")))
        assertTrue(options(Track("restricted:fixture:1", "受限样本")).isEmpty())
        assertTrue(calls.isEmpty())
    }

    @Test fun noActionsForUnconfirmedRowsOrHiddenControls() {
        for (frame in listOf(state.copy(currentIndex = -1), state.copy(playbackTurn = 0),
            state.copy(pending = duplicate), state.copy(failed = duplicate), state.copy(changingQuality = true))) {
            live = frame
            val menu = menu(frame)
            assertTrue(menu.open())
            for (action in PlayerSongAction.entries) {
                assertNull(actions.command(menu, checkNotNull(menu.token), action) { true })
            }
        }
        val hidden = menu(enabled = false)
        for (action in PlayerSongAction.entries) assertNull(actions.command(hidden, Any(), action) { true })
    }

    @Test fun staleSheetAccountOrRepeatedRecordingNeverGetsRetargeted() {
        for (action in PlayerSongAction.entries) {
            for (next in listOf(null, state.copy(playbackTurn = 24), state.copy(currentIndex = 1),
                state.copy(queue = listOf(duplicate)), state.copy(pending = duplicate),
                state.copy(failed = song), state.copy(changingQuality = true))) {
                live = state
                val menu = menu()
                assertTrue(menu.open())
                val run = checkNotNull(actions.command(menu, checkNotNull(menu.token), action) { true })
                live = next
                run()
            }
            live = state
            val menu = menu()
            assertTrue(menu.open())
            val stale = checkNotNull(actions.command(menu, checkNotNull(menu.token), action) { true })
            menu.dismiss()
            assertTrue(menu.open())
            val second = checkNotNull(menu.token)
            stale()
            assertSame(second, menu.token)
            var current = true
            val changed = checkNotNull(actions.command(menu, second, action) { current })
            current = false
            changed()
            assertNull(menu.token)
        }
        assertTrue(calls.isEmpty())
    }
}
