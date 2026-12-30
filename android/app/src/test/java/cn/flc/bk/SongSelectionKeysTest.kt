package cn.flc.bk

import android.view.KeyEvent
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class SongSelectionKeysTest {
    private val calls = mutableListOf<String>()
    private val first = mutableStateOf<() -> Unit>({ calls.add("first") })
    private val second = mutableStateOf<() -> Unit>({ calls.add("second") })
    private val timers = mutableListOf<() -> Unit>()
    private val keys = SongSelectionKeys { hold ->
        Job().also { job -> timers.add { if (job.isActive) hold() } }
    }
    private fun key(
        code: Int = KeyEvent.KEYCODE_SPACE, up: Boolean = false, selecting: Boolean = false,
        device: Int = 1, repeat: Int = 0, modified: Boolean = false, cancelled: Boolean = false
    ) = keys.handle(code, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN,
        device, repeat, modified, cancelled, selecting) { calls.add("clear") }

    @Test fun onlyAHoldStartsSelectionAndReleasingOrRepeatingCannotUndoIt() {
        assertFalse(key())
        keys.focused(first, true)
        assertTrue(key())
        assertTrue(key(up = true))
        timers.single()()
        assertTrue(calls.isEmpty())
        assertTrue(key())
        assertTrue(key(repeat = 1))
        assertEquals(2, timers.size)
        timers.last()()
        key(repeat = 3, selecting = true)
        key(up = true, selecting = true)
        assertEquals(listOf("first"), calls)
        assertTrue(key(selecting = true))
        assertTrue(key(repeat = 1, selecting = true))
        assertTrue(key(up = true, selecting = true))
        assertEquals(listOf("first", "first"), calls)
        assertEquals(2, timers.size)
    }

    @Test fun focusTransferWindowBlurInterruptionAndStaleEventsCancelTheHold() {
        keys.focused(first, true)
        key()
        keys.focused(second, true)
        keys.focused(first, false)
        assertFalse(key(up = true, selecting = true))
        key()
        keys.cancel()
        key()
        assertFalse(key(KeyEvent.KEYCODE_TAB))
        key()
        assertTrue(key(up = true, cancelled = true))
        key()
        assertTrue(key(up = true, modified = true))
        timers.forEach { it() }
        assertTrue(calls.isEmpty())
        assertTrue(key(selecting = true))
        assertFalse(key(up = true, selecting = true, device = 2))
        assertTrue(key(up = true, selecting = true))
        assertEquals(listOf("second"), calls)
        keys.focused(second, false)
        assertFalse(key(selecting = true))
    }

    @Test fun onlyPairedUnmodifiedEscapeClearsAnActiveSelection() {
        val esc = KeyEvent.KEYCODE_ESCAPE
        assertFalse(key(esc))
        assertFalse(key(esc, selecting = true, modified = true))
        assertFalse(key(esc, selecting = true, up = true))
        assertTrue(key(esc, selecting = true))
        assertTrue(key(esc, selecting = true, up = true, cancelled = true))
        assertTrue(key(esc, selecting = true))
        assertTrue(key(esc, selecting = true, repeat = 3))
        assertTrue(calls.isEmpty())
        assertTrue(key(esc, selecting = true, up = true))
        assertFalse(key(esc, selecting = true, up = true))
        assertEquals(listOf("clear"), calls)
    }

    @Test fun mediaMenuAndTextShortcutsStayAvailable() {
        keys.focused(first, true)
        for (code in listOf(KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_F10, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BACK)) {
            assertFalse(key(code, selecting = true))
            assertFalse(key(code, selecting = true, up = true))
        }
        assertFalse(key(modified = true, selecting = true))
        assertTrue(calls.isEmpty())
        assertTrue(timers.isEmpty())
    }
}
