package cn.flc.bk.lyrics

import android.content.SharedPreferences

/** Desktop stroke percentages are relative to a 1 dp outline. Shadow lengths use dp
 * and the angle starts at the right, increasing clockwise in screen coordinates.
 */
internal data class FloatingEffects(
    val strokeWidth: Int = 100,
    val shadowEnabled: Boolean = false,
    val shadowColorMode: String = "cover",
    val shadowColor: String = "#000000",
    val shadowDepth: Int = 5,
    val shadowDirection: Int = 315,
    val shadowOpacity: Int = 50,
    val shadowRadius: Int = 10
) {
    init {
        require(strokeWidth in 0..200 && shadowDepth in 0..30 && shadowDirection in 0..360)
        require(shadowOpacity in 0..100 && shadowRadius in 0..40)
        require(shadowColorMode == "cover" || shadowColorMode == "custom")
        require(shadowColor.isNotEmpty() && validFloatingColor(shadowColor))
    }

    val needsCover get() = shadowEnabled && shadowColorMode == "cover" && shadowOpacity > 0

    fun resetShadow() = FloatingEffects(strokeWidth = strokeWidth, shadowEnabled = shadowEnabled)
}

/** Recover each field separately so a damaged color cannot reset independent typography.
 * Reading the same SharedPreferences snapshot as the other lyric settings requires no migration write.
 */
internal fun SharedPreferences.floatingEffects(): FloatingEffects {
    val defaults = FloatingEffects()
    fun number(key: String, max: Int, default: Int): Int = try {
        getInt(key, default).takeIf { it in 0..max } ?: default
    } catch (_: ClassCastException) { default }
    fun text(key: String) = try { getString(key, null) } catch (_: ClassCastException) { null }
    return FloatingEffects(
        number("floatingStrokeWidth", 200, defaults.strokeWidth),
        try { getBoolean("floatingShadowEnabled", false) } catch (_: ClassCastException) { false },
        text("floatingShadowColorMode")?.takeIf { it == "custom" || it == "cover" } ?: defaults.shadowColorMode,
        text("floatingShadowColor")?.takeIf { it.isNotEmpty() && validFloatingColor(it) } ?: defaults.shadowColor,
        number("floatingShadowDepth", 30, defaults.shadowDepth),
        number("floatingShadowDirection", 360, defaults.shadowDirection),
        number("floatingShadowOpacity", 100, defaults.shadowOpacity),
        number("floatingShadowRadius", 40, defaults.shadowRadius)
    )
}

internal fun SharedPreferences.Editor.writeFloatingEffects(effects: FloatingEffects) {
    putInt("floatingStrokeWidth", effects.strokeWidth)
    putBoolean("floatingShadowEnabled", effects.shadowEnabled)
    putString("floatingShadowColorMode", effects.shadowColorMode)
    putString("floatingShadowColor", effects.shadowColor)
    putInt("floatingShadowDepth", effects.shadowDepth)
    putInt("floatingShadowDirection", effects.shadowDirection)
    putInt("floatingShadowOpacity", effects.shadowOpacity)
    putInt("floatingShadowRadius", effects.shadowRadius)
}
