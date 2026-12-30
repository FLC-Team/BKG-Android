package cn.flc.bk.player

import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

class InkCoverTest {
    @Test fun stationaryInkHasSeparateWetDryAndFeatheredAreasAtHalfTime() {
        val side = 128
        val paper = inkField(side)
        assertArrayEquals(paper, inkField(side))
        val alpha = paper.map { it ushr 24 }
        assertEquals(1, alpha.min())
        assertEquals(254, alpha.max())
        val half = alpha.map { (5 * it - 2 * 255).coerceIn(0, 255) }
        assertTrue(half.count { it == 255 } > paper.size / 6)
        assertTrue(half.count { it == 0 } > paper.size / 6)
        assertTrue(half.count { it in 1..254 } > paper.size / 8)
        // A circular wipe would reveal the entire ring at the same instant.
        val ring = half.filterIndexed { index, _ ->
            val dx = (index % side + .5) / side - .5
            val dy = (index / side + .5) / side - .5
            abs(hypot(dx, dy) - .35) < .005
        }
        assertTrue(0 in ring && 255 in ring)
    }
}
