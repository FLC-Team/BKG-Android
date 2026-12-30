package cn.flc.bk.lyrics

import org.junit.Assert.*
import org.junit.Test

class LyricCopyTest {
    private val timeline = LyricTimeline(listOf(
        LyricLine(0, ""),
        LyricLine(100, "蓝 * 方块", translation = "blue square", reading = "lan"),
        LyricLine(150, "    "),
        LyricLine(200, "🟠  圆形"),
        LyricLine(250, "蓝 * 方块")
    ))

    @Test fun copyUsesOnlyDisplayedMainTextAndTheAvailableTranslationOfTheSelectedLine() {
        assertEquals("蓝 * 方块", timeline.clipText(1, LyricCopyAction.LINE))
        assertEquals("蓝 * 方块\nblue square", timeline.clipText(1, LyricCopyAction.TRANSLATED))
        assertEquals("蓝 * 方块\n🟠  圆形\n蓝 * 方块", timeline.clipText(3, LyricCopyAction.ALL))
        assertNull(timeline.clipText(4, LyricCopyAction.TRANSLATED))
        assertNull(timeline.clipText(3, LyricCopyAction.TRANSLATED))
        for (index in listOf(-1, 0, 2, 5)) assertNull(timeline.clipText(index, LyricCopyAction.LINE))
    }

    @Test fun refusesTheWholeWriteBeforeAnOverflowIncludingSeparatorsAndSurrogates() {
        val full = "🟠".repeat(LYRIC_CLIP_LIMIT / 2)
        val single = LyricTimeline(listOf(LyricLine(0, full)))
        assertEquals(full, single.clipText(0, LyricCopyAction.ALL))
        for (extra in listOf("A", "AB")) {
            val row = LyricLine(0, full.dropLast(2), translation = extra)
            val test = LyricTimeline(listOf(row, LyricLine(1, extra)))
            val expected = if (extra.length == 1) row.text + "\nA" else null
            assertEquals(expected, test.clipText(0, LyricCopyAction.ALL))
            assertEquals(expected, test.clipText(0, LyricCopyAction.TRANSLATED))
        }
        val huge = LyricTimeline(listOf(LyricLine(0, "首"), LyricLine(1, full + "末")))
        val copy = LyricCopy(huge) { true }
        assertTrue(copy.open(0))
        assertEquals(ClipResult.TOO_LONG, copy.copy(copy.menu!!, LyricCopyAction.ALL) { fail() })
        assertNull(huge.clipText(1, LyricCopyAction.LINE))
    }

    @Test fun onlyTheCurrentVisibleMenuMayWriteOnceAndFailuresCanBeRetriedExplicitly() {
        var valid = true
        val copy = LyricCopy(timeline) { valid && it == 1 }
        val writes = mutableListOf<String>()
        fun open(): LyricCopy.Request {
            assertTrue(copy.open(1))
            return checkNotNull(copy.menu)
        }
        assertFalse(copy.open(3))
        val old = open()
        assertTrue(old.translation)
        copy.close(old)
        val current = open()
        fun choose(request: LyricCopy.Request) = copy.copy(request, LyricCopyAction.LINE) { writes.add(it) }
        assertEquals(ClipResult.STALE, choose(old))
        assertSame(current, copy.menu)
        assertEquals(ClipResult.COPIED, choose(current))
        assertEquals(ClipResult.STALE, choose(current))
        assertEquals(ClipResult.COPIED, copy.copy(open(), LyricCopyAction.TRANSLATED) { assertEquals("蓝 * 方块\nblue square", it) })
        assertEquals(ClipResult.FAILED, copy.copy(open(), LyricCopyAction.LINE) { throw SecurityException() })
        val revoked = open()
        valid = false
        assertEquals(ClipResult.STALE, choose(revoked))
        assertFalse(copy.open(1))
        valid = true
        val retired = open()
        copy.dispose()
        assertEquals(ClipResult.STALE, choose(retired))
        assertFalse(copy.open(1))
        assertEquals(listOf("蓝 * 方块"), writes)
    }
}
