package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackEventsTest {
    @Test fun onlyConsecutiveIdenticalObservationsCollapse() {
        val events = PlaybackEvents()
        val pause = PlaybackEvent(PlaybackReason.MEDIA_PAUSE, lowPower = false, background = false)
        val hidden = pause.copy(background = true)
        val saving = hidden.copy(lowPower = true)
        for (item in listOf(pause, pause, hidden, saving, saving, pause)) events.record(item)
        assertEquals(listOf(pause, hidden, saving, pause), events.snapshot())
    }

    @Test fun exportIsDetachedAndSessionResetDropsAllEarlierEvents() {
        val events = PlaybackEvents()
        val input = PlaybackReason.entries.map { PlaybackEvent(it, lowPower = true, background = true) }
        input.forEach(events::record)
        val captured = events.snapshot()
        assertEquals(input.takeLast(8), captured)
        events.clear()
        assertTrue(events.snapshot().isEmpty())
        events.record(input.first())
        assertEquals(listOf(input.first()), events.snapshot())
        assertEquals(input.takeLast(8), captured)
    }
}
