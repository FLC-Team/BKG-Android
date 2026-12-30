package cn.flc.bk.player

import android.view.KeyEvent.*
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerInputTest {
    private fun PlayerKeys.down(
        code: Int, ctrl: Boolean = false, modified: Boolean = false, repeat: Int = 0,
        searching: Boolean = false, turn: Long? = 1L
    ) = handle(code, ACTION_DOWN, ctrl, modified, repeat, false, searching, turn)

    private fun PlayerKeys.up(
        code: Int, ctrl: Boolean = false, modified: Boolean = false, cancelled: Boolean = false,
        searching: Boolean = false, turn: Long? = 1L
    ) = handle(code, ACTION_UP, ctrl, modified, 0, cancelled, searching, turn)

    @Test fun firstProposalAndStaleReleasesCannotOpenThePlayerButTransportStillWorks() {
        val mini = PlayerKeys(PlayerArea.Capsule)
        assertEquals(PlayerKey.Pass, mini.down(KEYCODE_F, turn = null))
        assertEquals(PlayerKey.Pass, mini.down(KEYCODE_F, repeat = 1, turn = 2L))
        assertEquals(PlayerKey.Pass, mini.up(KEYCODE_F, turn = 2L))
        for (replacement in listOf(null, 3L)) {
            assertEquals(PlayerKey.Consume, mini.down(KEYCODE_F, turn = 2L))
            assertEquals(PlayerKey.Consume, mini.up(KEYCODE_F, turn = replacement))
        }
        assertEquals(PlayerKey.Consume, mini.down(KEYCODE_SPACE, turn = null))
        assertEquals(PlayerKey.Toggle, mini.up(KEYCODE_SPACE, turn = 2L))
        // A restored, paused queue can have a current row before the first live listen.
        assertEquals(PlayerKey.Consume, mini.down(KEYCODE_F, turn = 0L))
        assertEquals(PlayerKey.Expand, mini.up(KEYCODE_F, turn = 0L))
        val full = PlayerKeys(PlayerArea.Full)
        full.down(KEYCODE_F, turn = null)
        assertEquals(PlayerKey.Close, full.up(KEYCODE_F, turn = null))
    }

    @Test fun shortcutIsLocalAndFiresOnlyOnceWhenControlIsReleasedFirst() {
        for (area in PlayerArea.entries) {
            val keys = PlayerKeys(area)
            assertEquals(PlayerKey.Consume, keys.down(KEYCODE_DPAD_RIGHT, ctrl = true))
            assertEquals(PlayerKey.Consume, keys.down(KEYCODE_DPAD_RIGHT, ctrl = true, repeat = 1))
            assertEquals(PlayerKey.Pass, keys.up(KEYCODE_CTRL_LEFT))
            assertEquals(PlayerKey.Next, keys.up(KEYCODE_DPAD_RIGHT))
            assertEquals(PlayerKey.Pass, keys.up(KEYCODE_DPAD_RIGHT))
            assertEquals(PlayerKey.Consume, keys.down(KEYCODE_DPAD_LEFT, ctrl = true))
            assertEquals(PlayerKey.Previous, keys.up(KEYCODE_DPAD_LEFT, ctrl = true))
        }
    }

    @Test fun navigationButtonsAndMediaKeysRemainWithFocusedWidgetOrAndroid() {
        for (area in PlayerArea.entries) {
            val keys = PlayerKeys(area)
            for (code in listOf(KEYCODE_DPAD_LEFT, KEYCODE_DPAD_RIGHT, KEYCODE_ENTER, KEYCODE_TAB,
                KEYCODE_BACK, KEYCODE_MENU, KEYCODE_MEDIA_PLAY_PAUSE, KEYCODE_MEDIA_NEXT, KEYCODE_VOLUME_UP)) {
                assertEquals(PlayerKey.Pass, keys.down(code))
                assertEquals(PlayerKey.Pass, keys.up(code))
            }
            assertEquals(PlayerKey.Pass, keys.down(KEYCODE_DPAD_LEFT, ctrl = true, modified = true))
            assertEquals(PlayerKey.Pass, keys.down(KEYCODE_SPACE, modified = true))
        }
    }

    @Test fun cancellationOrLeavingAnOverlayCannotIssueItsDeferredCommand() {
        val keys = PlayerKeys(PlayerArea.Full)
        assertEquals(PlayerKey.Consume, keys.down(KEYCODE_SPACE))
        assertEquals(PlayerKey.Consume, keys.up(KEYCODE_SPACE, cancelled = true))
        keys.down(KEYCODE_F)
        keys.reset()
        assertEquals(PlayerKey.Pass, keys.up(KEYCODE_F))
        assertEquals(PlayerKey.Pass, keys.down(KEYCODE_F, repeat = 2))
        keys.down(KEYCODE_L)
        assertEquals(PlayerKey.Consume, keys.up(KEYCODE_L, ctrl = true))
        keys.down(KEYCODE_DPAD_LEFT, ctrl = true)
        assertEquals(PlayerKey.Consume, keys.up(KEYCODE_DPAD_LEFT, modified = true))
    }

    @Test fun onlyTheOpenPlayerSwitchesLyricsAndEscapeLeavesCapsuleHostAlone() {
        val mini = PlayerKeys(PlayerArea.Capsule)
        val full = PlayerKeys(PlayerArea.Full)
        assertEquals(PlayerKey.Pass, mini.down(KEYCODE_ESCAPE))
        assertEquals(PlayerKey.Pass, mini.down(KEYCODE_L))
        mini.down(KEYCODE_F)
        assertEquals(PlayerKey.Expand, mini.up(KEYCODE_F))
        full.down(KEYCODE_F)
        assertEquals(PlayerKey.Close, full.up(KEYCODE_F))
        full.down(KEYCODE_ESCAPE)
        assertEquals(PlayerKey.Close, full.up(KEYCODE_ESCAPE))
        full.down(KEYCODE_L)
        assertEquals(PlayerKey.Lyrics, full.up(KEYCODE_L))
        full.down(KEYCODE_SPACE)
        assertEquals(PlayerKey.Toggle, full.up(KEYCODE_SPACE))
    }

    @Test fun queueSearchLeavesTypingAndWordNavigationAlone() {
        val queue = PlayerKeys(PlayerArea.Queue)
        assertEquals(PlayerKey.Consume, queue.down(KEYCODE_F, ctrl = true))
        assertEquals(PlayerKey.Search, queue.up(KEYCODE_F))
        for (code in listOf(KEYCODE_F, KEYCODE_L, KEYCODE_SPACE)) {
            assertEquals(PlayerKey.Pass, queue.down(code, searching = true))
        }
        assertEquals(PlayerKey.Pass, queue.down(KEYCODE_DPAD_LEFT, ctrl = true, searching = true))
        assertEquals(PlayerKey.Consume, queue.down(KEYCODE_ESCAPE, searching = true))
        assertEquals(PlayerKey.Close, queue.up(KEYCODE_ESCAPE, searching = true))
        queue.down(KEYCODE_DPAD_RIGHT, ctrl = true)
        assertEquals(PlayerKey.Consume, queue.up(KEYCODE_DPAD_RIGHT, searching = true))
    }
}
