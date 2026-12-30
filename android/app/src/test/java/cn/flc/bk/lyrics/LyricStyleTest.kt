package cn.flc.bk.lyrics

import androidx.compose.ui.text.style.TextAlign
import org.junit.Assert.*
import org.junit.Test

class LyricStyleTest {
    @Test fun protectedPlayerPreviewKeepsOtherEditsAndRequiresAnExplicitOptInToUnmaskAgain() {
        val opening = LyricSettings(offset = 50, showProfanity = true)
        val session = StyleDraft(opening)
        session.value.value = opening.copy(offset = 150, segmentLyrics = true, font = "mono")
        val imported = LyricSettings(size = 28, spacing = 10)
        session.maskPreview()
        val retained = imported.copy(offset = 150, segmentLyrics = true, font = "mono")
        assertFalse(session.value.value.showProfanity)
        assertEquals(retained, imported.applyEdits(session.initial, session.value.value, false))
        val explicit = session.value.value.copy(showProfanity = true)
        assertEquals(retained.copy(showProfanity = true), imported.applyEdits(session.initial, explicit, false))
        assertEquals(imported.copy(offset = 150), imported.applyEdits(session.initial, explicit, true))
    }

    @Test fun textChoicesAreIndependentWhenAnotherWindowOrImportSavesFirst() {
        fun options(bits: Int) = LyricSettings(segmentLyrics = bits and 1 != 0, showProfanity = bits and 2 != 0)
        assertEquals(options(0), LyricSettings())
        for (before in 0..3) for (edit in 0..3) for (latest in 0..3) {
            val initial = options(before)
            val draft = options(edit)
            val imported = options(latest).copy(offset = 200, script = "traditional", reading = true)
            val merged = imported.applyEdits(initial, draft, false)
            val changed = before xor edit
            val expected = options((latest and changed.inv()) or (edit and changed))
            assertEquals(imported.copy(segmentLyrics = expected.segmentLyrics,
                showProfanity = expected.showProfanity), merged)
            assertEquals(imported, imported.applyEdits(initial, draft, true))
        }
    }

    @Test fun desktopStepsStayDiscreteAndClampAtBounds() {
        assertEquals(36, wheelArcs.snapWheelValue(31f))
        assertEquals(54, wheelArcs.snapWheelValue(56.99f))
        assertEquals(60, wheelArcs.snapWheelValue(57f))
        assertEquals(144, wheelArcs.snapWheelValue(180f))
        assertEquals(100, wheelSpacings.snapWheelValue(99f))
        assertEquals(125, wheelSpacings.snapWheelValue(122.5f))
        assertEquals(150, wheelSpacings.snapWheelValue(151f))
        for (range in listOf(wheelArcs, wheelSpacings)) {
            range.forEach { assertEquals(it, range.snapWheelValue(it.toFloat())) }
        }
    }

    @Test fun draftPreservesUntouchedImportedFieldsAndConcurrentOffset() {
        val original = LyricSettings(wheel = true)
        val draft = original.copy(size = 28, wheelArcDegrees = 138, wheelOpening = "right", font = "mono")
        val imported = original.copy(wheel = false, wheelSpacingPercent = 145, centered = false, alignEnd = true,
            wheelPace = "old", blurPercent = 38, offset = -200, reading = true, spacing = 20)
        val merged = imported.applyEdits(original, draft, false)
        assertEquals(imported.copy(size = 28, wheelArcDegrees = 138, wheelOpening = "right", font = "mono"), merged)
        assertEquals(TextAlign.End, merged.textAlign)
        assertEquals(imported, imported.applyEdits(original, original, false))
    }

    @Test fun alignmentIsOneChoiceEvenIfOnlyOneFlagWasEdited() {
        val center = LyricSettings()
        val left = center.copy(centered = false)
        val right = left.copy(alignEnd = true)
        assertEquals(TextAlign.Start, right.applyEdits(center, left, false).textAlign)
        assertEquals(right, center.applyEdits(left, right, false))
        assertEquals(center, right.applyEdits(left, center, false))
        assertEquals(center, right.applyEdits(right, right.copy(centered = true), false))
    }

    @Test fun calibrationCanOnlyChangeItsOffsetAndDoesNotResurrectAStaleValue() {
        val original = LyricSettings(offset = 100)
        val current = LyricSettings(offset = 250, wheelPace = "old")
        val draft = original.copy(centered = false, wheelArcDegrees = 120)
        assertEquals(current, current.applyEdits(original, draft, true))
        assertEquals(current.copy(offset = 0), current.applyEdits(original, draft.copy(offset = 0), true))
    }
}
