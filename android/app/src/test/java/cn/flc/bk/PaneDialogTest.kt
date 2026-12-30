package cn.flc.bk

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import org.junit.Assert.*
import org.junit.Test

class PaneDialogTest {
    @Test fun offsetsRespectInsetOriginAsymmetricPanesAndBothHingeAxes() {
        val window = IntRect(96, 58, 1096, 858)
        fun offset(area: IntRect) = DialogPane(window, area).dialogOffset()
        assertEquals(IntOffset.Zero, offset(window))
        assertEquals(IntOffset(-300, 0), offset(window.copy(right = 496)))
        assertEquals(IntOffset(210, 0), offset(window.copy(left = 516)))
        assertEquals(IntOffset(0, -250), offset(window.copy(bottom = 358)))
        assertEquals(IntOffset(0, 160), offset(window.copy(top = 378)))
        assertEquals(IntOffset(210, 160), offset(window.copy(left = 516, top = 378)))
    }

    @Test fun foldingChangesOnlyPlatformWidthOnDefaultWidthDialogs() {
        val window = IntRect(0, 0, 1024, 768)
        val split = DialogPane(window, window.copy(right = 506))
        val original = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false,
            securePolicy = SecureFlagPolicy.SecureOn, decorFitsSystemWindows = false)
        assertSame(original, original.forPane(null))
        val folded = original.forPane(split)
        assertFalse(folded.usePlatformDefaultWidth)
        assertFalse(folded.dismissOnBackPress)
        assertFalse(folded.dismissOnClickOutside)
        assertFalse(folded.decorFitsSystemWindows)
        assertEquals(SecureFlagPolicy.SecureOn, folded.securePolicy)
        assertSame(folded, folded.forPane(split))
    }
}
