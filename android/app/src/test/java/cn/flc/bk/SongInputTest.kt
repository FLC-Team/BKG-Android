package cn.flc.bk

import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.*
import org.junit.Test

class SongInputTest {
    private val keys = SongMenuKeys()
    private fun send(
        code: Int, up: Boolean = false, shift: Boolean = false, modified: Boolean = false,
        repeat: Int = 0, cancelled: Boolean = false
    ) = keys.handle(code, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN, shift, modified, repeat, cancelled)

    @Test fun menuAndShiftF10OpenExactlyOnceAfterRelease() {
        for (key in listOf(KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_F10)) {
            val shift = key == KeyEvent.KEYCODE_F10
            assertEquals(SongInputAction.Consume, send(key, shift = shift))
            assertEquals(SongInputAction.Consume, send(key, shift = shift, repeat = 3))
            assertEquals(SongInputAction.Open, send(key, up = true))
            assertEquals(SongInputAction.Pass, send(key, up = true))
        }
    }

    @Test fun aCancelledKeyOrLostRowFocusDoesNotTransferToAnotherSong() {
        val key = KeyEvent.KEYCODE_MENU
        assertEquals(SongInputAction.Consume, send(key))
        assertEquals(SongInputAction.Consume, send(key, up = true, cancelled = true))
        assertEquals(SongInputAction.Consume, send(key))
        keys.cancel()
        assertEquals(SongInputAction.Pass, send(key, repeat = 1))
        assertEquals(SongInputAction.Pass, send(key, up = true))
    }

    @Test fun navigationPlaybackAndOtherShortcutsAreNeverClaimed() {
        for (code in listOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_MEDIA_PLAY
        )) {
            assertEquals(SongInputAction.Pass, send(code))
            assertEquals(SongInputAction.Pass, send(code, up = true))
            assertEquals(SongInputAction.Pass, send(code, shift = true))
        }
        assertEquals(SongInputAction.Pass, send(KeyEvent.KEYCODE_F10))
        assertEquals(SongInputAction.Pass, send(KeyEvent.KEYCODE_F10, shift = true, modified = true))
        assertEquals(SongInputAction.Pass, send(KeyEvent.KEYCODE_MENU, modified = true))
        assertEquals(SongInputAction.Pass, send(KeyEvent.KEYCODE_MENU, shift = true))
    }

    @Test fun leaveTouchesLongPressesPrimaryClicksWheelAndStylusToTheirExistingHandlers() {
        val press = PointerEventType.Press
        assertTrue(capturesSongMenu(PointerType.Mouse, press, true))
        assertFalse(capturesSongMenu(PointerType.Mouse, press, false))
        assertFalse(capturesSongMenu(PointerType.Mouse, PointerEventType.Scroll, true))
        assertFalse(capturesSongMenu(PointerType.Mouse, PointerEventType.Move, true))
        for (tool in listOf(PointerType.Touch, PointerType.Stylus, PointerType.Eraser)) {
            assertFalse(capturesSongMenu(tool, press, false))
            assertFalse(capturesSongMenu(tool, press, true))
        }
    }

    @Test fun wheelDragOtherButtonsLostReleaseAndLeavingTheRowAllCancelTheMouseMenu() {
        val start = Offset(4f, 4f)
        fun continues(
            event: PointerEventType, position: Offset = start, second: Boolean = true,
            other: Boolean = false, consumed: Boolean = false
        ) = continuesSongMenu(event, start, position, IntSize(300, 66), 8f, second, other, consumed)
        assertTrue(continues(PointerEventType.Move, Offset(6f, 9f)))
        assertTrue(continues(PointerEventType.Release, second = false))
        assertFalse(continues(PointerEventType.Move, second = false))
        assertFalse(continues(PointerEventType.Scroll))
        assertFalse(continues(PointerEventType.Exit))
        assertFalse(continues(PointerEventType.Release, other = true))
        assertFalse(continues(PointerEventType.Release, consumed = true))
        assertFalse(continues(PointerEventType.Release, Offset(12f, 12f)))
        assertFalse(continues(PointerEventType.Release, Offset(-1f, 4f)))
    }
}
