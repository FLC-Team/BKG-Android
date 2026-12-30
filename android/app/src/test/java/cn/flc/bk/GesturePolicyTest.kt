package cn.flc.bk

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import cn.flc.bk.player.SleepPlan
import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class GesturePolicyTest {
    @Test fun settingsFailClosedForUnknownValuesAndRespectDisabledSides() {
        val prefs = GesturePreferences.read(mapOf("left" to "Disabled", "right" to 123,
            "strength" to "Off", "distance" to "unknown"))
        assertEquals(SongSwipeAction.Disabled, prefs.swipeLeft)
        assertEquals(SongSwipeAction.Queue, prefs.swipeRight)
        assertEquals(TouchStrength.Off, prefs.strength)
        assertEquals(1f, prefs.sensitivity)
        assertTrue(SwipeDistance.Short.factor < SwipeDistance.Normal.factor)
        assertTrue(SwipeDistance.Normal.factor < SwipeDistance.Long.factor)
    }

    @Test fun feedbackCoalescesNestedAndRepeatedTicks() {
        val gate = TouchRateLimit()
        assertTrue(gate.accept(0, GestureCue.Hold))
        assertFalse(gate.accept(20, GestureCue.Hold))
        assertFalse(gate.accept(50, GestureCue.Tick))
        assertTrue(gate.accept(55, GestureCue.Tick))
        assertTrue(gate.accept(100, GestureCue.Success))
    }

    @Test fun pullUsesUnconsumedDistanceAndRespectsCancellation() {
        val events = mutableListOf<Boolean>()
        var ticks = 0
        val pull = PullDismiss(60f, 1000f, {}, { events.add(it) }, { ticks++ })
        val user = NestedScrollSource.UserInput
        fun down() = pull.apply { start(); direction(1f, 14f, 8f) }
        fun extra(px: Float) = pull.onPostScroll(Offset.Zero, Offset(0f, px), user).y
        down()
        assertEquals(0f, pull.onPostScroll(Offset(0f, 100f), Offset.Zero, user).y)
        assertEquals(0f, pull.onPostScroll(Offset.Zero, Offset(0f, 140f), NestedScrollSource.SideEffect).y)
        assertEquals(65f, extra(65f))
        assertEquals(-65f, pull.onPreScroll(Offset(0f, -90f), user).y)
        pull.end(true)
        down()
        extra(100f)
        pull.end(false, 2000f)
        down()
        extra(15f)
        pull.end(true, 1300f)
        down()
        extra(30f)
        pull.end(true, 1300f)
        down()
        extra(80f)
        extra(5f)
        pull.end(true)
        assertEquals(listOf(false, false, false, true, true), events)
        assertEquals(3, ticks)
        pull.start()
        pull.direction(16f, 14f, 8f)
        assertEquals(0f, extra(100f))
        pull.end(true)
        assertEquals(5, events.size)
    }

    @Test fun sleepUsesMonotonicTimeAndNeverTreatsAnInvalidValueAsEndOfSong() {
        assertNull(SleepPlan.create(0, 100, 11))
        assertNull(SleepPlan.create(1, 100, 11))
        val one = checkNotNull(SleepPlan.create(-1, 100, 11))
        assertNull(one.deadline)
        assertEquals(11L, one.turn)
        val time = checkNotNull(SleepPlan.create(15, 100, 11))
        assertNull(time.turn)
        assertEquals(899900L, time.remaining(200))
        assertEquals(0L, time.remaining(900150))
    }

    @Test fun undoExpiresAfterFiveSecondsEvenWhenTheNoticeIsLate() {
        val missed = FavoriteResult(Track("id", "Title"), true, at = 100)
        assertFalse(missed.valid(99))
        assertTrue(missed.valid(5099))
        assertFalse(missed.valid(5100))
    }
}
