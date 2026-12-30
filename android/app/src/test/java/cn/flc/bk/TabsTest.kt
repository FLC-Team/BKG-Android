package cn.flc.bk

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class TabsTest {
    @Test fun activationCannotCrossInputDevicesOrAnUnfocusedWindow() {
        val keys = TabKeys()
        fun space(action: Int, device: Int = 1, focused: Boolean = true) =
            keys.handle(KeyEvent.KEYCODE_SPACE, action, false, 0, false, false, device, focused)
        assertEquals(TabCommand.Consume, space(KeyEvent.ACTION_DOWN))
        assertEquals(TabCommand.Consume, space(KeyEvent.ACTION_UP, device = 2))
        assertEquals(TabCommand.Consume, space(KeyEvent.ACTION_UP))
        assertEquals(TabCommand.Consume, space(KeyEvent.ACTION_DOWN, focused = false))
        assertEquals(TabCommand.Consume, space(KeyEvent.ACTION_UP))
        assertEquals(TabCommand.Consume, space(KeyEvent.ACTION_DOWN))
        assertEquals(TabCommand.Consume, space(KeyEvent.ACTION_UP, focused = false))
        assertEquals(TabCommand.Consume, space(KeyEvent.ACTION_DOWN))
        assertEquals(TabCommand.Activate, space(KeyEvent.ACTION_UP))
    }

    @Test fun scrollOnlyEnoughToRevealAClippedTab() {
        val widths = listOf(54, 90, 80, 50)
        // Starts at 0, 60, 156, 242. The final edge is 292.
        assertEquals(92, tabOffset(widths, 6, 3, 200, 0))
        assertEquals(60, tabOffset(widths, 6, 1, 200, 92))
        assertEquals(71, tabOffset(widths, 6, 2, 200, 71))
        assertEquals(0, tabOffset(widths, 6, 0, 200, 71))
        assertEquals(156, tabOffset(widths, 6, 2, 70, 0))
        assertEquals(0, tabOffset(widths, 6, 2, 400, 100))
        assertNull(tabOffset(widths, 6, -1, 200, 0))
        assertNull(tabOffset(widths, 6, 4, 200, 0))
        assertNull(tabOffset(widths, 6, 1, 0, 0))
        assertNull(tabOffset(listOf(89, 0, 34), 6, 2, 99, 0))
    }

    @Test fun everyTabCanBeRevealedAfterRemeasuringTheRow() {
        val widths = listOf(88, 123, 72, 95, 90, 108, 99, 117, 111)
        for (viewport in listOf(136, 224, 430, 999)) {
            var offset = 0
            for (tab in listOf(8, 0, 2, 6, 5, 1, 3, 4, 7, 8, 0)) {
                offset = checkNotNull(tabOffset(widths, 12, tab, viewport, offset))
                val start = widths.take(tab).sum() + 12 * tab
                assertTrue(start >= offset && start + widths[tab] <= offset + viewport)
            }
        }
    }

    @Test fun activationRequiresOneMatchingReleaseWithoutModifiersOrFocusLoss() {
        val state = TabKeys()
        fun event(code: Int, down: Boolean = true, repeat: Int = 0, modified: Boolean = false, cancelled: Boolean = false) =
            state.handle(code, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, modified, repeat, cancelled, false)
        for (code in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_CENTER)) {
            assertEquals(TabCommand.Consume, event(code))
            assertEquals(TabCommand.Consume, event(code, repeat = 2))
            assertEquals(TabCommand.Activate, event(code, false))
            assertEquals(TabCommand.Consume, event(code, false))
            event(code)
            assertEquals(TabCommand.Consume, event(code, false, cancelled = true))
            event(code)
            state.reset()
            assertEquals(TabCommand.Consume, event(code, false))
            event(code)
            assertEquals(TabCommand.Consume, event(code, false, modified = true))
        }
        for (code in listOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_VOLUME_UP)) {
            assertEquals(TabCommand.Pass, event(code))
            assertEquals(TabCommand.Pass, event(code, false))
        }
        assertEquals(TabCommand.Pass, event(KeyEvent.KEYCODE_DPAD_RIGHT, modified = true))
        assertEquals(TabCommand.Pass, event(KeyEvent.KEYCODE_DPAD_RIGHT, false, modified = true))
    }

    @Test fun logicalOrderFollowsLayoutDirectionAndDoesNotActivate() {
        fun command(code: Int, rtl: Boolean): TabCommand {
            val state = TabKeys()
            assertEquals(TabCommand.Consume, state.handle(code, KeyEvent.ACTION_DOWN, false, 0, false, rtl))
            return state.handle(code, KeyEvent.ACTION_UP, false, 0, false, rtl)
        }
        assertEquals(TabCommand.Previous, command(KeyEvent.KEYCODE_DPAD_LEFT, false))
        assertEquals(TabCommand.Next, command(KeyEvent.KEYCODE_DPAD_LEFT, true))
        assertEquals(TabCommand.Next, command(KeyEvent.KEYCODE_DPAD_RIGHT, false))
        assertEquals(TabCommand.Previous, command(KeyEvent.KEYCODE_DPAD_RIGHT, true))
        assertEquals(TabCommand.First, command(KeyEvent.KEYCODE_MOVE_HOME, true))
        assertEquals(TabCommand.Last, command(KeyEvent.KEYCODE_MOVE_END, false))
    }
}
