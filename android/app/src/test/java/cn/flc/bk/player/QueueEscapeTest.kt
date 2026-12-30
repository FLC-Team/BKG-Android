package cn.flc.bk.player

import android.view.KeyEvent.*
import org.junit.Assert.assertEquals
import org.junit.Test

class QueueEscapeTest {
    private val keys = QueueEscapeKeys()

    private fun press(
        action: Int, code: Int = KEYCODE_ESCAPE, device: Int = 1, modified: Boolean = false,
        repeat: Int = 0, cancelled: Boolean = false, focused: Boolean = true
    ) = keys.handle(code, action, device, modified, repeat, cancelled, focused)

    @Test fun repeatedEscapeClosesOnlyOneLayerOnTheMatchingRelease() {
        assertEquals(PlayerKey.Consume, press(ACTION_DOWN))
        assertEquals(PlayerKey.Consume, press(ACTION_DOWN, repeat = 1))
        assertEquals(PlayerKey.Consume, press(ACTION_DOWN, repeat = 2))
        assertEquals(PlayerKey.Close, press(ACTION_UP))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
    }

    @Test fun anAlreadyHeldKeyCannotCloseANewlyOpenedQueueOrReachTheChild() {
        assertEquals(PlayerKey.Consume, press(ACTION_DOWN, repeat = 3))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
        press(ACTION_DOWN)
        assertEquals(PlayerKey.Consume, press(ACTION_UP, device = 2))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
    }

    @Test fun modifierChangesCannotConvertAChordToAnEscape() {
        assertEquals(PlayerKey.Pass, press(ACTION_DOWN, modified = true))
        assertEquals(PlayerKey.Pass, press(ACTION_UP, modified = true))
        assertEquals(PlayerKey.Pass, press(ACTION_DOWN, modified = true))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
        press(ACTION_DOWN)
        assertEquals(PlayerKey.Consume, press(ACTION_UP, modified = true))
        press(ACTION_DOWN)
        assertEquals(PlayerKey.Pass, press(ACTION_DOWN, KEYCODE_SHIFT_LEFT, modified = true))
        assertEquals(PlayerKey.Pass, press(ACTION_UP, KEYCODE_SHIFT_LEFT))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
    }

    @Test fun cancellationAlsoInvalidatesRepeats() {
        press(ACTION_DOWN)
        assertEquals(PlayerKey.Consume, press(ACTION_UP, cancelled = true))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
        press(ACTION_DOWN)
        assertEquals(PlayerKey.Consume, press(ACTION_DOWN, repeat = 1, cancelled = true))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
    }

    @Test fun aWindowSwitchOrQueueDisposalInvalidatesAPendingRelease() {
        press(ACTION_DOWN)
        keys.reset()
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
        assertEquals(PlayerKey.Consume, press(ACTION_DOWN, focused = false))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
        press(ACTION_DOWN)
        assertEquals(PlayerKey.Consume, press(ACTION_UP, focused = false))
        assertEquals(PlayerKey.Consume, press(ACTION_UP))
        press(ACTION_DOWN)
        assertEquals(PlayerKey.Close, press(ACTION_UP))
    }

    @Test fun otherCommandsStayWithTheFocusedControlOrAndroid() {
        for (code in listOf(KEYCODE_F, KEYCODE_BACK, KEYCODE_TAB, KEYCODE_MEDIA_NEXT, KEYCODE_DPAD_LEFT)) {
            assertEquals(PlayerKey.Pass, press(ACTION_DOWN, code))
            assertEquals(PlayerKey.Pass, press(ACTION_UP, code))
        }
    }
}
