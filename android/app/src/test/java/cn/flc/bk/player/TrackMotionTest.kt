package cn.flc.bk.player

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import org.junit.Assert.*
import org.junit.Test

class TrackMotionTest {
    @Test fun desktopGlyphsCrossAtDifferentOpacityAndRotationSpeeds() {
        assertEquals(GlyphPose(0f, .65f, -12f), glyphPose(0f, true))
        assertEquals(GlyphPose(1f, 1f, 0f), glyphPose(0f, false))
        assertEquals(1f, glyphPose(140f / 180, true).opacity, .00001f)
        assertTrue(glyphPose(.5f, false).angle in 10f..12f)
        assertEquals(GlyphPose(0f, .65f, 12f), glyphPose(1f, false))
        assertEquals(1f, glyphPose(1f, true).scale, 0f)
    }

    @Test fun fullPlayerUsesTheSamePhysicalDistanceForArtLabelsAndLyrics() {
        val poses = mapOf(
            TrackChange.NEXT to (TrackPose(20) to TrackPose(-20)),
            TrackChange.PREVIOUS to (TrackPose(-20) to TrackPose(20)),
            TrackChange.AUTO to (TrackPose(y = 10) to TrackPose(y = -8)),
            TrackChange.SELECT to (TrackPose(y = 16) to TrackPose(y = -12)),
            TrackChange.SHUFFLE to (TrackPose(scale = .96f) to TrackPose(scale = 1.02f))
        )
        for (change in TrackChange.entries) {
            val motion = TrackMotion(change, capsule = false)
            assertEquals(poses.getValue(change), motion.enter to motion.exit)
            assertEquals(220, motion.enterMs)
            assertEquals(160, motion.exitMs)
        }
        val scaled = object : Density {
            override val density = 2.5f
            override val fontScale = 1.8f
        }
        val next = TrackMotion(TrackChange.NEXT, capsule = false)
        assertEquals(IntOffset(50, 0), next.enter.offset(scaled))
        assertEquals(IntOffset(-50, 0), next.exit.offset(scaled))
        assertTrue(TrackMotion.enterEase.transform(.5f) > .9f)
        assertTrue(next.exitEase.transform(.5f) < .4f)
        assertEquals(.802f, TrackMotion.fadeEase.transform(.5f), .005f)
    }

    @Test fun capsuleUsesPureCrossfadeForContinuationAndAnIndependentTravelBudget() {
        val poses = mapOf(
            TrackChange.NEXT to (TrackPose(12) to TrackPose(-12)),
            TrackChange.PREVIOUS to (TrackPose(-12) to TrackPose(12)),
            TrackChange.AUTO to (TrackPose() to TrackPose()),
            TrackChange.SELECT to (TrackPose(y = 12) to TrackPose(y = -10)),
            TrackChange.SHUFFLE to (TrackPose(scale = .96f) to TrackPose(scale = 1.02f))
        )
        for (change in TrackChange.entries) {
            val motion = TrackMotion(change, capsule = true)
            assertEquals(poses.getValue(change), motion.enter to motion.exit)
            assertEquals(if (change == TrackChange.AUTO) 220 else 180, motion.enterMs)
            assertEquals(motion.enterMs, motion.exitMs)
            assertEquals(TrackMotion.enterEase, motion.exitEase)
        }
    }
}
