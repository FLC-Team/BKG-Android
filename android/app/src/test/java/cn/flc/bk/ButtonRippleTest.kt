package cn.flc.bk

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonRippleTest {
    @Test fun originIsThePressAndTheWaveReachesEveryCornerBeforeDisappearing() {
        assertEquals(600, BUTTON_RIPPLE_MS)
        val point = Offset(8f, 30f)
        val size = Size(48f, 48f)
        val frames = (0..600 step 30).map { rippleFrame(size, point, it.toFloat() / BUTTON_RIPPLE_MS) }
        assertTrue(frames.all { it.origin == point })
        assertTrue(frames.zipWithNext().all { (a, b) -> a.radius < b.radius && a.alpha > b.alpha })
        assertEquals(0f, frames.first().radius, 0f)
        assertEquals(50f, frames.last().radius, .001f)
        assertEquals(0f, frames.last().alpha, 0f)
    }

    @Test fun missingPositionUsesCenterAndExtendedTouchAreaKeepsRealCoordinates() {
        val size = Size(48f, 32f)
        assertEquals(Offset(24f, 16f), rippleFrame(size, Offset.Unspecified, .2f).origin)
        assertEquals(Offset(24f, 16f), rippleFrame(size, Offset(Float.NaN, 8f), .2f).origin)
        val outside = Offset(-4f, 33f)
        assertEquals(outside, rippleFrame(size, outside, .25f).origin)
        assertEquals(0f, rippleFrame(size, outside, -.1f).radius, 0f)
        assertEquals(0f, rippleFrame(size, outside, 1.1f).alpha, 0f)
    }
}
