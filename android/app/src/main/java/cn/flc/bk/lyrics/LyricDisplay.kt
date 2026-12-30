package cn.flc.bk.lyrics

import java.util.IdentityHashMap

internal val lyricFonts = mapOf("system" to "系统", "serif" to "衬线", "mono" to "等宽")
internal val lyricScripts = mapOf("original" to "原文", "simplified" to "简体", "traditional" to "繁體")

/** The visual ranges of one explicitly timed token, in reading order. A token can wrap across
 * several rows. Share its fill by the measured widths, never by estimated character durations.
 */
internal data class LyricFragment(
    val from: Int, val until: Int, val left: Float, val right: Float, val rtl: Boolean
) {
    val width get() = (right - left).coerceAtLeast(0f)
}

internal data class LyricFill(val fragment: LyricFragment, val fraction: Float) {
    val completed get() = if (fraction >= 1f) fragment.until else fragment.from
    val edge get() = if (fragment.rtl) fragment.right - fragment.width * fraction
        else fragment.left + fragment.width * fraction
    // These are layout coordinates. Either edge can lie beyond the untranslated viewport.
    val clipLeft get() = if (fragment.rtl) edge else fragment.left
    val clipRight get() = if (fragment.rtl) fragment.right else edge
}

internal fun List<LyricFragment>.fillAt(fraction: Float): LyricFill? {
    if (isEmpty()) return null
    if (fraction >= 1f) return LyricFill(last(), 1f)
    var remaining = fold(0f) { total, part -> total + part.width } * fraction.coerceAtLeast(0f)
    for (part in this) {
        if (remaining < part.width) return LyricFill(part, remaining / part.width)
        remaining -= part.width
    }
    return LyricFill(last(), 1f)
}

/** An oversized line follows the active visual row without hiding the beginning or end. */
internal fun lyricAnchor(rowHeight: Int, viewport: Int, focus: Int?): Int {
    if (rowHeight <= viewport || viewport <= 0) return rowHeight / 2
    val half = viewport / 2
    return (focus ?: half).coerceIn(half, rowHeight - half)
}

/** A Japanese or Korean source may contain entire rows written only in Han characters.
 * Detect kana and Hangul by Unicode script, including half-width kana and decomposed jamo.
 */
internal fun String.hasKanaOrHangul(checkActive: () -> Unit): Boolean {
    var i = 0
    var nextCheck = 1024
    while (i < length) {
        if (i >= nextCheck) {
            checkActive()
            nextCheck = i + 1024
        }
        val code = codePointAt(i)
        if (code >= 0x1100) when (Character.UnicodeScript.of(code)) {
            Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.HANGUL -> return true
            else -> Unit
        }
        i += Character.charCount(code)
    }
    return false
}

/** Protect originals across the whole source but decide separately for each translation.
 * Repeated LRC timestamps share the same source string. Inspect and transform that string
 * once per render, without sharing a timed line or retaining any cache beyond the render.
 */
internal fun LyricTimeline.displayCopy(
    checkActive: () -> Unit = {},
    convert: (String) -> String
): LyricTimeline {
    val languages = IdentityHashMap<String, Boolean>()
    val converted = IdentityHashMap<String, String>()
    val mapped = IdentityHashMap<String, TimedPhrase>()
    fun foreign(text: String) = languages.getOrPut(text) { text.hasKanaOrHangul(checkActive) }
    fun phrase(text: String): String {
        if (text.isBlank()) return text
        checkActive()
        val next = convert(text)
        return if (next == text || next.isBlank()) text else next
    }
    fun rendered(text: String) = converted.getOrPut(text) { phrase(text) }
    val protectOriginal = lines.any {
        checkActive()
        foreign(it.text)
    }
    var changed = false
    val result = lines.map { line ->
        checkActive()
        val text = if (protectOriginal) line.text else rendered(line.text)
        val translation = if (foreign(line.translation)) line.translation else rendered(line.translation)
        val output = when {
            text === line.text -> line
            line.words.isEmpty() -> line.copy(text = text)
            else -> mapped[line.text]?.repeatAt(line, checkActive)
                ?: line.reindex(text, checkActive, ::phrase).also { mapped[line.text] = TimedPhrase(line, it) }
        }
        if (output !== line || translation !== line.translation) changed = true
        if (translation === line.translation) output else output.copy(translation = translation)
    }
    return if (changed) LyricTimeline(result) else this
}

/** Repeated enhanced-LRC stamps can share a very long phrase but not its absolute
 * timing. Reuse the converted indices only if the original token boundaries agree.
 */
private class TimedPhrase(val source: LyricLine, val display: LyricLine) {
    fun repeatAt(line: LyricLine, checkActive: () -> Unit): LyricLine? {
        if (line.words.size != source.words.size) return null
        val words = line.words.mapIndexed { index, word ->
            if (index % 1024 == 0) checkActive()
            val original = source.words[index]
            if (word.from != original.from || word.until != original.until) return null
            val position = display.words[index]
            word.copy(from = position.from, until = position.until)
        }
        return line.copy(text = display.text, words = words)
    }
}

/** Map corresponding code-point boundaries to UTF-16 indices without splitting a surrogate pair. */
private fun LyricLine.reindex(display: String, checkActive: () -> Unit, convert: (String) -> String): LyricLine {
    val positions = IntArray(text.length + 1) { -1 }
    var source = 0
    var target = 0
    var scanned = 0
    positions[0] = 0
    while (source < text.length && target < display.length) {
        if (scanned++ % 1024 == 0) checkActive()
        source += Character.charCount(text.codePointAt(source))
        target += Character.charCount(display.codePointAt(target))
        positions[source] = target
    }
    if (source == text.length && target == display.length) {
        val mapped = words.mapIndexed { index, word ->
            if (index % 1024 == 0) checkActive()
            val from = positions.getOrNull(word.from) ?: return this
            val until = positions.getOrNull(word.until) ?: return this
            if (from < 0 || until <= from) return this
            word.copy(from = from, until = until)
        }
        return copy(text = display, words = mapped)
    }
    // For a length-changing phrase, convert each timed token independently. Never guess its new bounds.
    val result = StringBuilder()
    var cursor = 0
    val mapped = words.mapIndexed { index, word ->
        if (index % 1024 == 0) checkActive()
        if (word.from !in cursor..text.length || word.until !in (word.from + 1)..text.length ||
            text[word.from].isLowSurrogate() || text[word.until - 1].isHighSurrogate()) return this
        if (cursor < word.from) result.append(convert(text.substring(cursor, word.from)))
        val from = result.length
        result.append(convert(text.substring(word.from, word.until)))
        cursor = word.until
        word.copy(from = from, until = result.length)
    }
    if (cursor < text.length) result.append(convert(text.substring(cursor)))
    return copy(text = result.toString(), words = mapped)
}
