package cn.flc.bk.lyrics

import java.util.Locale

internal const val LYRIC_FALLBACK_MS = 3_000L
internal const val MAX_LYRIC_ESTIMATE_MS = 20_000L

private val credits = setOf(
    "作词", "词", "填词", "作曲", "曲", "编曲", "词曲", "作词作曲", "作词作曲编曲",
    "演唱", "原唱", "翻唱", "歌手", "歌名", "作词人", "作曲人", "词曲作者", "作者",
    "制作", "制作人", "出品", "出品人", "监制", "录音", "录音师", "混音", "混音师",
    "和声", "和音", "母带", "母带处理", "发行", "企划", "策划", "吉他", "贝斯", "钢琴",
    "lyrics", "lyricsby", "lyricist", "composer", "composedby", "musicby", "arranger",
    "arrangedby", "singer", "artist", "vocals", "producer", "producedby"
)

/** Require an explicit role and colon. Script conversion and word spacing can
 * change the visible prefix, but a mention of a role in a verse is ordinary text.
 */
internal fun isLyricCredit(text: String): Boolean {
    for (i in 0 until minOf(text.length, 48)) {
        if (text[i] != ':' && text[i] != '：') continue
        val role = buildString(i) {
            for (j in 0 until i) {
                val c = text[j]
                if (c.isWhitespace() || c in "\uFEFF/／、&") continue
                append(when (c) {
                    '詞' -> '词'
                    '編' -> '编'
                    '製' -> '制'
                    '監' -> '监'
                    '錄' -> '录'
                    '聲' -> '声'
                    '帶' -> '带'
                    '處' -> '处'
                    '發' -> '发'
                    '劃' -> '划'
                    '貝' -> '贝'
                    '鋼' -> '钢'
                    else -> c
                })
            }
        }
        return role.lowercase(Locale.ROOT) in credits
    }
    return false
}

/** Check once when creating a brush. A zero-length mark inside a held word
 * must not turn the preceding part of the line into a completed prefix.
 */
internal val LyricLine.hasOverlappingWords: Boolean
    get() = (1 until words.size).any { words[it - 1].endMs > words[it].startMs }

/** Index original KRC tokens in text order. Prefix maxima find the first unfinished
 * token even when a later voice finishes first. Suffix minima bound the search on seek.
 */
internal class OverlappingWords(private val words: List<LyricWord>) {
    private val ends = LongArray(words.size)
    private val starts = LongArray(words.size)

    init {
        for (i in words.indices) ends[i] = if (i == 0) words[i].endMs else maxOf(ends[i - 1], words[i].endMs)
        for (i in words.indices.reversed()) starts[i] = if (i == words.lastIndex) words[i].startMs
            else minOf(starts[i + 1], words[i].startMs)
    }

    private fun firstUnfinished(ms: Long): Int {
        var low = 0
        var high = words.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (ends[mid] <= ms) low = mid + 1 else high = mid
        }
        return low
    }

    fun activeAt(ms: Long): Boolean {
        var i = firstUnfinished(ms)
        while (i < words.size && starts[i] <= ms) {
            val word = words[i++]
            if (word.startMs <= ms && ms < word.endMs) return true
        }
        return false
    }

    /** Emit the completed ranges and moving glyphs. Return the last glyph with
     * ink in text order, even when a previous voice is still holding a note.
     */
    inline fun paint(ms: Long, completed: (Int, Int) -> Unit, partial: (LyricWord, Float) -> Unit): LyricWord? {
        var i = firstUnfinished(ms)
        var last = words.getOrNull(i - 1)
        var from = if (i > 0) words.first().from else -1
        var until = if (i > 0) words[i - 1].until else 0
        while (i < words.size && starts[i] <= ms) {
            val word = words[i++]
            if (word.endMs <= ms) {
                last = word
                if (from < 0) from = word.from
                until = word.until
            } else {
                if (from >= 0) completed(from, until)
                from = -1
                if (ms > word.startMs) {
                    last = word
                    partial(word, word.progress(ms))
                }
            }
        }
        if (from >= 0) completed(from, until)
        return last
    }
}
