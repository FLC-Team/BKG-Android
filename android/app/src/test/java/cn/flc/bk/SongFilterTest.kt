package cn.flc.bk

import android.view.KeyEvent
import androidx.compose.runtime.mutableStateOf
import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class SongFilterTest {
    private val input = SongListInput(mutableStateOf("北"), mutableStateOf(emptySet()), mutableStateOf(true))
    private val keys = SongFilterEscape(input, input.filter.value)
    private fun send(
        key: Int = KeyEvent.KEYCODE_ESCAPE, up: Boolean = false, device: Int = 1,
        repeat: Int = 0, modified: Boolean = false, cancelled: Boolean = false, focused: Boolean = true
    ) = keys.handle(key, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN, device,
        modified, repeat, cancelled, focused)

    @Test fun explicitResetClearsBothFiltersAndAnyOldSelectionEvenWithEmptyText() {
        input.selected.value = setOf("old")
        input.clearFilters()
        assertTrue(input.selected.value.isEmpty())
        assertFalse(input.matchedOnly.value)
        assertEquals("", input.filter.value)
        input.matchedOnly.value = true
        input.selected.value = setOf("local")
        input.clearFilters()
        assertTrue(input.selected.value.isEmpty())
        assertFalse(input.matchedOnly.value)
    }

    @Test fun totalsDescribeTheCurrentScopeRatherThanTheNumberPlayable() {
        assertEquals("共 1 首歌曲", songFilterCount(1, 1, false, false))
        assertEquals("找到 0 首 / 共 3 首", songFilterCount(0, 3, true, false))
        assertEquals("找到 3 首 / 共 3 首", songFilterCount(3, 3, true, false))
        assertEquals("已加载 4 首歌曲", songFilterCount(4, 4, false, true))
        assertEquals("找到 2 首 / 已加载 4 首", songFilterCount(2, 4, true, true))
    }

    @Test fun escapeClearsOnlyTheTextOnReleaseAndPreservesOriginalOccurrenceNumbers() {
        val tracks = listOf(Track("first", "样本", "北"), Track("second", "南"), Track("third", "北"))
        val ordered = SongOrder.Descending.arrange(tracks)
        assertEquals(listOf(2, 0), ordered.filter { it.value.matches(input.filter.value) }.map { it.index })
        assertTrue(send())
        assertTrue(send(repeat = 3))
        assertEquals("北", input.filter.value)
        assertTrue(send(up = true))
        assertEquals("", input.filter.value)
        assertTrue(input.matchedOnly.value)
        assertEquals(listOf(2, 1, 0), ordered.filter { it.value.matches(input.filter.value) }.map { it.index })
        assertEquals(listOf("first", "second", "third"), tracks.map { it.id })
        assertFalse(send())
        assertFalse(send(up = true))
    }

    @Test fun selectionChangedTextAndUnrelatedInputsTakePrecedence() {
        input.selected.value = setOf("first")
        assertFalse(send())
        assertFalse(send(up = true))
        assertEquals(setOf("first"), input.selected.value)
        assertEquals("北", input.filter.value)
        input.selected.value = emptySet()
        for (code in listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
            assertFalse(send(code))
            assertFalse(send(code, up = true))
        }
        assertFalse(send(modified = true))
        assertFalse(send(modified = true, up = true))
        assertTrue(send())
        input.changeFilter("新词")
        assertFalse(send(up = true))
        assertEquals("新词", input.filter.value)
    }

    @Test fun differentDeviceUnpairedReleaseFocusLossAndCancellationCannotClearTheQuery() {
        send(up = true)
        send()
        send(up = true, device = 2)
        send()
        send(up = true, cancelled = true)
        send()
        send(up = true, focused = false)
        send()
        keys.reset()
        send(up = true)
        send()
        send(KeyEvent.KEYCODE_B)
        send(up = true)
        assertEquals("北", input.filter.value)
    }
}
