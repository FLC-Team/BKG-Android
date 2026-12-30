package cn.flc.bk.lyrics

import androidx.compose.runtime.saveable.SaverScope
import cn.flc.bk.RestoreResult
import org.junit.Assert.*
import org.junit.Test

class FloatingOptionsTest {
    private val scope = object : SaverScope {
        override fun canBeSaved(value: Any) = true
    }

    @Test fun efficientModeSuppressesMotionWithoutForgettingBlurOrWordPreferences() {
        val defaults = FloatingOptions()
        assertTrue(defaults.animateLines)
        assertTrue(defaults.transitionBlur)
        assertFalse(defaults.efficientMode)
        for (transition in listOf(false, true)) {
            for (blur in listOf(false, true)) {
                val full = defaults.copy(transitionEnabled = transition, transitionBlur = blur)
                val reduced = full.copy(efficientMode = true)
                assertEquals(transition, full.animateLines)
                assertFalse(reduced.animateLines)
                assertEquals(blur, reduced.transitionBlur)
                assertEquals(full, reduced.copy(efficientMode = false))
                assertTrue(reduced.highlightWords(LyricSettings(highlightWords = true)))
                assertFalse(reduced.highlightWords(LyricSettings(highlightWords = false)))
                assertTrue(reduced.copy(karaoke = "word").highlightWords(LyricSettings(highlightWords = false)))
                assertFalse(reduced.copy(karaoke = "line").highlightWords(LyricSettings(highlightWords = true)))
            }
        }
    }

    @Test fun savedDraftKeepsAllChoicesAndBothPreviousShapesRestoreWithMotionDefaults() {
        val original = FloatingOptions(24, "auto", "center", "mint", hidePaused = true, karaoke = "line",
            activeColor = "#1178Af", effects = FloatingEffects(shadowEnabled = true, shadowRadius = 37))
        val draft = original.copy(transitionEnabled = false, transitionBlur = false, efficientMode = true)
        val saved = with(floatingDraftSaver) { scope.save(draft) } as List<*>
        assertEquals(21, saved.size)
        assertEquals(draft, floatingDraftSaver.restore(saved))
        val previous = saved.take(18)
        assertEquals(original, floatingDraftSaver.restore(previous))
        val retiredSongOnly = previous.take(4) + false + previous.drop(4)
        assertEquals(original, floatingDraftSaver.restore(retiredSongOnly))
        assertNull(floatingDraftSaver.restore(previous.dropLast(1)))
        assertNull(floatingDraftSaver.restore(saved.dropLast(1)))
    }

    @Test fun motionChangesParticipateInConflictDetectionAndRollback() {
        val original = FloatingOptions()
        val draft = original.copy(efficientMode = true)
        val imported = original.copy(transitionBlur = false)
        val writes = mutableListOf<FloatingOptions>()
        assertNull(commitFloatingOptions(imported, original, draft) { writes.add(it) })
        assertTrue(writes.isEmpty())
        assertEquals(RestoreResult.REVERTED, commitFloatingOptions(original, original, draft) {
            writes.add(it)
            it == original
        })
        assertEquals(listOf(draft, original), writes)
    }
}
