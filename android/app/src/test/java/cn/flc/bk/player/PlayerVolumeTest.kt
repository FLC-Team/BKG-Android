package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlayerVolumeTest {
    @Test fun noSettingPreservesPreviousUnityAndBothCurvesHaveExactEndpoints() {
        val original = PlayerVolume()
        assertEquals(100, original.percent)
        for (curved in listOf(false, true)) {
            assertEquals(1f, original.gain(curved), 0f)
            assertEquals(0f, original.adjust(-10).gain(curved), 0f)
            assertEquals(1f, original.adjust(150).gain(curved), 0f)
            assertEquals(0f, original.toggle().gain(curved), 0f)
        }
    }

    @Test fun pcCurveIsMonotoneAndNeverChangesTheDisplayedPercentage() {
        val half = PlayerVolume(50)
        assertEquals(.5f, half.gain(false), .000001f)
        assertEquals(.32287566f, half.gain(true), .000001f)
        assertEquals(50, half.percent)
        var previous = 0f
        for (x in 1..100) {
            val level = PlayerVolume(x)
            assertTrue(level.gain(true) > previous)
            assertTrue(level.gain(true) <= level.gain(false))
            previous = level.gain(true)
        }
    }

    @Test fun temporaryMuteAndZeroBothRestoreTheLastUserLevel() {
        val initial = PlayerVolume().adjust(42)
        val muted = initial.toggle()
        assertTrue(muted.muted)
        assertEquals(42, muted.percent)
        assertEquals(initial, muted.toggle())
        val zero = muted.adjust(0).adjust(0)
        assertTrue(zero.muted)
        assertEquals(0, zero.percent)
        assertEquals(42, zero.lastAudible)
        assertEquals(initial, zero.toggle())
        assertEquals(initial, muted.adjust(42))
        assertEquals(PlayerVolume(18), zero.adjust(18))
        assertEquals(18, zero.adjust(18).adjust(0).toggle().percent)
    }
}
