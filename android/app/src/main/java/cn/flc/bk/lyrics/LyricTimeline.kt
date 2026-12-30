package cn.flc.bk.lyrics

import java.nio.charset.CharacterCodingException
import java.util.Base64
import org.json.JSONException
import org.json.JSONObject

/** Time in the source after applying the file offset, before per-version calibration. */
internal data class LyricWord(val from: Int, val until: Int, val startMs: Long, val endMs: Long) {
    /** Both brushes use media time plus calibration, so audio zero is at the offset. */
    fun clippedForPlayback(offset: Int): LyricWord {
        val zero = offset.toLong()
        return if (startMs >= zero) this else copy(startMs = zero, endMs = maxOf(zero, endMs))
    }

    fun progress(positionMs: Long): Float = when {
        positionMs < startMs -> 0f
        positionMs >= endMs -> 1f
        else -> (positionMs - startMs).toFloat() / (endMs - startMs)
    }
}

internal data class LyricLine(
    val startMs: Long,
    val text: String,
    val endMs: Long? = null,
    val words: List<LyricWord> = emptyList(),
    val translation: String = "",
    val reading: String = "",
    val krc: Boolean = false,
    // Keep source metadata through text conversion and caption merging.
    val hasSourceWords: Boolean = words.isNotEmpty(),
    // Preserve the distinction between two plain timestamps and supplied language metadata.
    val inferredPair: Boolean = false
) {
    fun seekMs(offsetMs: Int) = (startMs - offsetMs.coerceIn(-500, 500)).coerceAtLeast(0)

    /** Return the last started token, also when the user seeks backwards into a pause. */
    fun wordAt(positionMs: Long): LyricWord? {
        var low = 0
        var high = words.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (words[middle].startMs <= positionMs) low = middle + 1 else high = middle
        }
        return words.getOrNull(low - 1)
    }

    // Tokens are ordered by onset, not by end. The frame clocks need this bound repeatedly.
    val lastWordEndMs: Long? = words.maxOfOrNull { it.endMs }

    // Enhanced LRC may carry inline timestamps, but only KRC drives word highlighting.
    val hasKrcTiming get() = krc && hasSourceWords && words.isNotEmpty()

    /** Match the desktop zero boundary after both offsets. The brush reads playback
     * time plus calibration, so audio time zero is represented by the offset here.
     */
    fun clippedForPlayback(offset: Int): LyricLine {
        if (!hasKrcTiming || words.first().startMs >= offset) return this
        return copy(words = words.map { it.clippedForPlayback(offset) })
    }

    // Some KRC containers include the instrumental break in their overall row duration.
    val sungUntilMs get() = lastWordEndMs?.takeIf { krc && it > startMs }
        ?: endMs?.takeIf { it > startMs }
}

internal data class LyricTimeline(val lines: List<LyricLine>) {
    val rows = LyricRows(lines)

    /** Positive calibration advances only the displayed lyrics. Before the first line, return -1. */
    fun activeIndex(positionMs: Long, offsetMs: Int): Int {
        var low = 0
        var high = lines.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (lines[middle].seekMs(offsetMs) <= positionMs) low = middle + 1 else high = middle
        }
        return low - 1
    }

    /** Floating captions keep source-time eligibility even when the start is calibrated. */
    fun breakProgress(positionMs: Long, index: Int, offsetMs: Int): Float? =
        rows.interval(positionMs, index, offsetMs)?.progress
}

private val fileOffset = Regex("""^\[offset:\s*([+-]?\d{1,10})\s*\]$""", RegexOption.IGNORE_CASE)
internal val lrcTime = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]""")
internal val krcTime = Regex("""^\[(\d{1,10}),(\d{1,10})\]""")
private val wordTime = Regex("""<(\d{1,10}),(\d{1,10})(?:,\d+)?>""")
private val inlineTime = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")

private fun MatchResult.clockMs(): Long? {
    val (minutes, seconds, fraction) = destructured
    if (seconds.toInt() >= 60) return null
    return minutes.toLong() * 60_000 + seconds.toLong() * 1000 + fraction.padEnd(3, '0').toLong()
}

/** Preserve absolute enhanced LRC stamps for source matching and explicit line ends.
 * Neither playback surface uses them to highlight individual words.
 */
private fun lrcLine(source: String, start: Long, offset: Long): LyricLine {
    if ('<' !in source) return LyricLine(start, source)
    val text = StringBuilder()
    val words = mutableListOf<LyricWord>()
    var cursor = 0
    var time = start
    var ordered = true
    for (mark in inlineTime.findAll(source)) {
        val next = (mark.clockMs() ?: continue) - offset
        if (next < time) ordered = false
        if (cursor < mark.range.first) {
            val from = text.length
            text.append(source, cursor, mark.range.first)
            words += LyricWord(from, text.length, time, next)
        }
        time = next
        cursor = mark.range.last + 1
    }
    if (cursor == 0) return LyricLine(start, source)
    val suffix = source.substring(cursor)
    val from = text.length
    text.append(suffix)
    if (!ordered) return LyricLine(start, text.toString())
    val ended = suffix.isBlank()
    if (suffix.isNotEmpty()) words += LyricWord(from, text.length, time, time)
    return LyricLine(start, text.toString(), time.takeIf { ended }, words)
}

/** Repeated LRC tags describe the same text at a different time, including the final boundary. */
private fun LyricLine.at(stamp: Long): LyricLine {
    val delta = stamp - startMs
    if (delta == 0L) return this
    return copy(startMs = stamp, endMs = endMs?.plus(delta), words = words.map {
        it.copy(startMs = it.startMs + delta, endMs = it.endMs + delta)
    })
}

/** Match atob and fatal UTF-8 decoding for optional annotations. MIME decoding would
 * also skip invalid punctuation and could turn damaged metadata into a different row.
 */
private fun decodeLanguage(value: String): String {
    val payload = value.removePrefix("\uFEFF").trimStart()
    if (payload.startsWith('{')) return payload
    val compact = payload.filterNot {
        it == ' ' || it == '\t' || it == '\r' || it == '\n' || it == '\u000C'
    }
    return Base64.getDecoder().decode(compact).decodeToString(throwOnInvalidSequence = true)
        .removePrefix("\uFEFF")
}

/** KRC language rows use original file order, even for blank or repeated time tags. */
private fun languageRows(value: String): Map<Int, List<String>> {
    return try {
        val content = JSONObject(decodeLanguage(value)).optJSONArray("content") ?: return emptyMap()
        buildMap {
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                // optInt would coerce unrelated values (including 1.5) and shadow type 1.
                val type = when ((item.opt("type") as? Number)?.toDouble()) {
                    0.0 -> 0
                    1.0 -> 1
                    else -> continue
                }
                if (containsKey(type)) continue
                val rows = item.optJSONArray("lyricContent") ?: continue
                put(type, List(rows.length()) { index ->
                    val row = rows.optJSONArray(index) ?: return@List ""
                    // Repeated timestamps share the same annotation. Classify whitespace
                    // once here so a large blank field never creates millions of preview rows.
                    if (type == 1) (row.opt(0) as? String).orEmpty().ifBlank { "" }
                    else (0 until row.length()).mapNotNull { row.opt(it) as? String }
                        .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
                })
            }
        }
    } catch (_: IllegalArgumentException) {
        // Optional Base64 metadata must not hide a valid original.
        emptyMap()
    } catch (_: CharacterCodingException) {
        // Do not overwrite a readable earlier translation with replacement characters.
        emptyMap()
    } catch (_: JSONException) {
        // Some providers return a truncated language field.
        emptyMap()
    }
}

/** Only a plain copy can be folded into a word-timed KRC part. Keep different
 * voices, contradictory annotations and explicit timing conflicts independent.
 */
private fun LyricLine.mergeRepeated(other: LyricLine): LyricLine? {
    if (this === other) return this
    if (translation.isNotEmpty() && other.translation.isNotEmpty() && translation != other.translation ||
        reading.isNotEmpty() && other.reading.isNotEmpty() && reading != other.reading) return null
    if (krc || other.krc) {
        if (hasSourceWords == other.hasSourceWords || text.isBlank()) return null
        if (endMs != null && endMs > startMs && other.endMs != null &&
            other.endMs > startMs && endMs != other.endMs) return null
    } else if (hasSourceWords && words.size == other.words.size && words != other.words) {
        // Equally detailed LRC voices may disagree on their onsets. Only a
        // missing final timestamp can be resolved from the other copy.
        if (endMs != null && other.endMs != null || words.indices.any { i ->
            val a = words[i]
            val b = other.words[i]
            a.startMs != b.startMs || a.from != b.from || a.until != b.until ||
                i != words.lastIndex && a.endMs != b.endMs
        }) return null
    }
    var timed = if (other.words.size > words.size ||
        other.words.size == words.size && endMs == null && other.endMs != null
    ) other else this
    // The denser copy can omit the final marker. Only extend an open suffix
    // when the sibling's explicit end is consistent with every authored onset.
    // KRC row lengths may include an instrumental tail. Never borrow one to
    // complete the final token of an open enhanced LRC row.
    val terminal = if (krc || other.krc) null else endMs ?: other.endMs
    val last = timed.words.lastOrNull()
    if (timed.endMs == null && terminal != null && last != null &&
        last.endMs == last.startMs && terminal >= last.startMs) {
        val completed = timed.words.toMutableList()
        completed[completed.lastIndex] = last.copy(endMs = terminal)
        timed = timed.copy(endMs = terminal, words = completed)
    }
    val translated = translation.ifEmpty { other.translation }
    val phonetic = reading.ifEmpty { other.reading }
    return if (timed.translation == translated && timed.reading == phonetic) timed
    else timed.copy(translation = translated, reading = phonetic)
}

/** Pair simultaneous LRC rows without guessing their language. A matching explicit
 * translation identifies its source even if the translated row came first. Otherwise
 * preserve the sole row carrying word times or a reading. Two independent annotated
 * rows must not overwrite one another, and plain pairs keep their original order.
 */
private fun LyricLine.pairWith(other: LyricLine, mirroredLrc: Boolean = false): LyricLine? {
    if (text == other.text) return mergeRepeated(other)
    if (!mirroredLrc && (krc || other.krc)) return null
    if (text.isBlank()) return other
    if (other.text.isBlank()) return this
    if (hasSourceWords && other.hasSourceWords) return null
    if (translation.isNotEmpty() || other.translation.isNotEmpty()) {
        return when {
            other.translation.isEmpty() && other.reading.isEmpty() && translation == other.text -> this
            translation.isEmpty() && reading.isEmpty() && other.translation == text -> other
            else -> null
        }
    }
    val authored = hasSourceWords || reading.isNotEmpty()
    val otherAuthored = other.hasSourceWords || other.reading.isNotEmpty()
    return when {
        authored && otherAuthored -> null
        otherAuthored && !authored -> other.copy(translation = text)
        else -> copy(translation = other.text, inferredPair = !authored && !otherAuthored && !mirroredLrc)
    }
}

/** Same-script plain voices at one timestamp must remain independent in the full
 * player, even with translation turned off. A change of script supports the phone's
 * stacked bilingual LRC convention. Never reclassify an explicit translation or reading.
 */
internal fun LyricTimeline.fullScreenVoices(checkActive: () -> Unit = {}): LyricTimeline {
    fun script(text: String): Character.UnicodeScript? {
        // A singer's label, Latin acronym or leading kanji need not identify the language.
        // Prefer kana and Hangul, including after shared Han characters, within a bounded scan.
        var first: Character.UnicodeScript? = null
        var i = 0
        while (i < minOf(128, text.length)) {
            val cp = text.codePointAt(i)
            if (Character.isLetter(cp)) {
                val found = Character.UnicodeScript.of(cp)
                when (found) {
                    Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA ->
                        return Character.UnicodeScript.HIRAGANA
                    Character.UnicodeScript.HANGUL -> return found
                    Character.UnicodeScript.HAN -> first = found
                    else -> if (first == null && found != Character.UnicodeScript.COMMON) first = found
                }
            }
            i += Character.charCount(cp)
        }
        return first
    }
    var split: ArrayList<LyricLine>? = null
    for ((index, line) in lines.withIndex()) {
        checkActive()
        if (!line.inferredPair || line.translation.isEmpty() || script(line.text) != script(line.translation)) {
            split?.add(line)
            continue
        }
        if (split == null) {
            split = ArrayList(lines.size + 1)
            split.addAll(lines.subList(0, index))
        }
        split.add(line.copy(translation = "", inferredPair = false))
        split.add(LyricLine(line.startMs, line.translation))
    }
    return if (split == null) this else LyricTimeline(split)
}

/** A provider may repeat a KRC language annotation as a standalone LRC caption.
 * Only an unannotated, untimed copy in a two-row group can be dropped safely.
 */
internal fun LyricLine.repeatsTranslationOf(source: LyricLine) =
    source.krc && source.translation.isNotEmpty() && source.text.isNotBlank() &&
        !krc && !hasSourceWords && translation.isEmpty() && reading.isEmpty() &&
        text == source.translation && text != source.text

/** A file may contain a translation, plain source and enhanced source in any order.
 * Merge identical text before choosing the bilingual pair, so the late timed copy
 * cannot be mistaken for a redundant translation. Keep independent KRC rows intact.
 */
private fun List<LyricLine>.pairLrcRows(): List<LyricLine> {
    val output = ArrayList<LyricLine>(size)
    var cursor = 0
    while (cursor < size) {
        val start = cursor
        val first = this[cursor++]
        while (cursor < size && this[cursor].startMs == first.startMs) cursor++
        if (cursor == start + 1) {
            output += first
            continue
        }
        if (cursor == start + 2) {
            val next = this[start + 1]
            val pair = when {
                next === first || next.repeatsTranslationOf(first) -> first
                first.repeatsTranslationOf(next) -> next
                else -> first.pairWith(next)
            }
            output += pair ?: first
            if (pair == null) output += next
            continue
        }
        // A null entry marks an ambiguous group. Never move a caption from a
        // plain copy to an arbitrary voice when several parts sing the same text.
        val copies = HashMap<String, LyricLine?>()
        val lrcTexts = HashSet<String>()
        // Resolve the authored parts first, even if several plain copies precede them.
        for (pass in 0..1) {
            for (i in start until cursor) {
                val line = this[i]
                if (line.hasSourceWords != (pass == 0)) continue
                if (!line.krc) lrcTexts += line.text
                if (line.text !in copies) copies[line.text] = line
                else copies[line.text] = copies[line.text]?.mergeRepeated(line)
            }
        }
        // A KRC row may replace an identical plain LRC in a bilingual pair.
        // Only the two original LRC texts establish that association.
        val bilingual = copies.size == 2 && lrcTexts.size == 2 && null !in copies.values
        var pending: LyricLine? = null
        for (i in start until cursor) {
            val source = this[i]
            if (source.text !in copies) continue
            val prior = pending
            val line = copies[source.text]
            if (line == null) {
                prior?.let { output += it }
                pending = null
                output += source
                continue
            }
            // Keep the timed part at its own position amongst simultaneous KRC voices.
            if (line.krc && line.hasSourceWords && !source.hasSourceWords) continue
            copies.remove(source.text)
            val paired = prior?.pairWith(line, bilingual)
            if (prior != null && paired == null) output += prior
            pending = paired ?: line
        }
        pending?.let { output += it }
    }
    return output
}

/** Retain literal text, spaces and UTF-16 boundaries for Compose's range measurement. */
private fun krcLine(source: String, start: Long, duration: Long): LyricLine {
    val text = StringBuilder()
    val words = mutableListOf<LyricWord>()
    var cursor = 0
    var wordStart = start
    var wordEnd = start
    var timedText = false
    fun appendTo(end: Int) {
        if (cursor >= end) return
        val from = text.length
        text.append(source, cursor, end)
        if (cursor > 0 && !timedText) timedText = (from until text.length).any { !text[it].isWhitespace() }
        words += LyricWord(from, text.length, wordStart, wordEnd)
    }
    for (mark in wordTime.findAll(source)) {
        appendTo(mark.range.first)
        cursor = mark.range.last + 1
        wordStart = start + mark.groupValues[1].toLong()
        wordEnd = wordStart + mark.groupValues[2].toLong()
    }
    if (cursor == 0) return LyricLine(start, source, start + duration)
    appendTo(source.length)
    // A broken token order is still readable as an ordinary timed line.
    val ordered = (1 until words.size).all { words[it - 1].startMs <= words[it].startMs }
    return LyricLine(start, text.toString(), start + duration, if (timedText && ordered) words else emptyList())
}

/** Parse decoded LRC/KRC without mutating the source. Apply file timing before sorting or clipping. */
internal fun parseLyrics(content: String): LyricTimeline {
    val rows = content.removePrefix("\uFEFF").lineSequence().map { it.trimStart() }
    var offset = 0L
    // A supplemental language block may provide only some rows or only one type.
    // Index by original row before expanding repeated stamps and sorting the lyrics.
    val annotations = arrayOf(HashMap<Int, String>(), HashMap<Int, String>())
    for (row in rows) {
        fileOffset.matchEntire(row.trimEnd())?.let { offset = it.groupValues[1].toLong() }
        if (row.startsWith("[language:", ignoreCase = true) && row.trimEnd().endsWith(']')) {
            languageRows(row.trimEnd().drop(10).dropLast(1).trim()).forEach { (type, values) ->
                values.forEachIndexed { index, value ->
                    if (value.isNotEmpty()) annotations[type][index] = value
                }
            }
        }
    }
    val result = mutableListOf<LyricLine>()
    var index = 0
    var expandedTiming = 0L
    for (row in rows) {
        val krc = krcTime.find(row)
        if (krc == null && !lrcTime.matchesAt(row, 0)) continue
        val translation = annotations[1][index].orEmpty()
        val reading = annotations[0][index].orEmpty()
        index++
        if (krc != null) {
            val start = krc.groupValues[1].toLong() - offset
            val duration = krc.groupValues[2].toLong()
            result += krcLine(row.substring(krc.range.last + 1), start, duration)
                .copy(translation = translation, reading = reading, krc = true)
        } else {
            var cursor = 0
            val stamps = mutableListOf<Long>()
            while (true) {
                val tag = lrcTime.matchAt(row, cursor) ?: break
                cursor = tag.range.last + 1
                stamps += (tag.clockMs() ?: continue) - offset
            }
            if (stamps.isEmpty()) continue
            val line = lrcLine(row.substring(cursor), stamps.first(), offset)
                .copy(translation = translation, reading = reading)
            // A short text can otherwise expand to billions of token objects via repeat tags.
            expandedTiming += stamps.size.toLong() * line.words.size
            checkLyric(expandedTiming <= 200_000L) { "重复的逐字时间过多，请精简时间标签" }
            for (stamp in stamps) result += line.at(stamp)
        }
    }
    if (result.none { it.text.isNotBlank() }) return LyricTimeline(emptyList())
    result.sortBy { it.startMs }
    return LyricTimeline(result.pairLrcRows())
}
