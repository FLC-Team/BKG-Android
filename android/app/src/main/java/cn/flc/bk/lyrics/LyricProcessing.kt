package cn.flc.bk.lyrics

import java.util.IdentityHashMap
import java.util.regex.Pattern

/** The dictionary supplies UTF-16 word boundaries, never replacement text or timing. */
internal fun interface LyricWordBreaks {
    fun visit(text: String, boundary: (Int) -> Unit)
}

private val profanity = Pattern.compile(
    "(motherfuck(?:ers?|ing)?|fuck(?:ers?|ing|ed|s)?|bullshit|shit(?:ty|ting|ted|s)?|" +
        "assholes?|bitch(?:es|ing)?|bastards?|damn(?:ed)?)|" +
        "[操艹草]你[妈媽]|[他她你][妈媽]的|[傻煞][逼屄]|[妈媽]的|王八蛋|狗娘[养養]的|[滚滾]蛋",
    Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
)

private fun englishWordPart(code: Int) = code == '_'.code || Character.isLetterOrDigit(code) ||
    Character.getType(code) == Character.LETTER_NUMBER.toInt() || Character.getType(code) == Character.OTHER_NUMBER.toInt()

/** Match the PC vocabulary before spacing, including across timing tags. Check the original
 * neighbors by code point (a preceding supplementary letter occupies two UTF-16 units).
 * All dictionary entries consist of single-unit graphemes, so masking preserves the offsets.
 */
private fun String.masked(checkActive: () -> Unit): String {
    if (isEmpty()) return this
    var result: StringBuilder? = null
    val matcher = profanity.matcher(this)
    var start = 0
    while (start < length) {
        checkActive()
        val stop = minOf(start + 2048, length)
        // Look past each cancellation checkpoint by more than the longest matching word.
        matcher.region(start, minOf(stop + 16, length))
        start = stop
        while (matcher.find() && matcher.start() < stop) {
            val from = matcher.start()
            val end = matcher.end()
            if (matcher.start(1) >= 0) {
                if (from > 0 && englishWordPart(codePointBefore(from))) continue
                if (end < length && englishWordPart(codePointAt(end))) continue
            }
            val output = result ?: StringBuilder(this).also { result = it }
            for (i in from until end) output[i] = '*'
            if (end > stop) start = end
        }
    }
    return result?.toString() ?: this
}

private fun han(code: Int) = code >= 0x2e80 && Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN

private fun String.hasAdjacentHan(checkActive: () -> Unit): Boolean {
    var previous = false
    var index = 0
    var scanned = 0
    while (index < length) {
        if (scanned++ % 1024 == 0) checkActive()
        val code = codePointAt(index)
        val current = han(code)
        if (previous && current) return true
        previous = current
        index += Character.charCount(code)
    }
    return false
}

/** Extra spaces precede the following token. A boundary at position p therefore shifts
 * only indices strictly greater than p. Keep the original ranges if the input was malformed.
 */
private class DisplayPhrase(val text: String, private val shifts: IntArray? = null) {
    fun applyTo(line: LyricLine, masked: String, checkActive: () -> Unit): LyricLine {
        if (text === line.text) return line
        if (shifts == null || line.words.isEmpty()) return line.copy(text = text)
        val words = line.words.mapIndexed { index, word ->
            if (index % 1024 == 0) checkActive()
            if (word.from !in line.text.indices || word.until !in word.from + 1..line.text.length ||
                line.text[word.from].isLowSurrogate() || line.text[word.until - 1].isHighSurrogate()) {
                return line.copy(text = masked)
            }
            word.copy(from = word.from + shifts[word.from], until = word.until + shifts[word.until])
        }
        return line.copy(text = text, words = words)
    }
}

/** Preserve punctuation, original whitespace and mixed scripts. Never split a grapheme
 * at a dictionary boundary unless the code points on both sides are Han characters.
 */
private fun String.spaced(words: LyricWordBreaks, checkActive: () -> Unit): DisplayPhrase {
    if (!hasAdjacentHan(checkActive)) return DisplayPhrase(this)
    var offsets: IntArray? = null
    var scanned = 0
    words.visit(this) { at ->
        if (scanned++ % 256 == 0) checkActive()
        if (at in 1 until length && han(codePointBefore(at)) && han(codePointAt(at))) {
            val shifts = offsets ?: IntArray(length + 1).also { offsets = it }
            shifts[at + 1] = 1
        }
    }
    val shifts = offsets ?: return DisplayPhrase(this)
    val output = StringBuilder(length)
    for (i in indices) {
        if (i % 1024 == 0) checkActive()
        if (shifts[i + 1] != 0) output.append(' ')
        output.append(this[i])
        shifts[i + 1] += shifts[i]
    }
    return DisplayPhrase(output.toString(), shifts)
}

/** One pass per distinct source string, not per repeated timestamp. Foreign-script
 * protection applies to spacing, not censorship. Phonetics and source times stay untouched.
 */
internal fun LyricTimeline.processDisplay(
    words: LyricWordBreaks?, showProfanity: Boolean, checkActive: () -> Unit = {}
): LyricTimeline {
    if (words == null && showProfanity) return this
    val languages = IdentityHashMap<String, Boolean>()
    val masks = IdentityHashMap<String, String>()
    val spaced = IdentityHashMap<String, DisplayPhrase>()
    fun foreign(text: String) = languages.getOrPut(text) { text.hasKanaOrHangul(checkActive) }
    fun mask(text: String) = if (showProfanity) text else masks.getOrPut(text) { text.masked(checkActive) }
    fun split(text: String) = spaced.getOrPut(text) { text.spaced(checkNotNull(words), checkActive) }
    val protect = words == null || lines.any {
        checkActive()
        foreign(it.text)
    }
    var changed = false
    val result = lines.map { line ->
        checkActive()
        val original = mask(line.text)
        val output = when {
            !protect && original.isNotEmpty() -> split(original).applyTo(line, original, checkActive)
            original !== line.text -> line.copy(text = original)
            else -> line
        }
        val translated = mask(line.translation)
        val caption = if (words == null || translated.isEmpty() || foreign(line.translation)) translated
            else split(translated).text
        if (output !== line || caption !== line.translation) changed = true
        if (caption === line.translation) output else output.copy(translation = caption)
    }
    return if (changed) LyricTimeline(result) else this
}
