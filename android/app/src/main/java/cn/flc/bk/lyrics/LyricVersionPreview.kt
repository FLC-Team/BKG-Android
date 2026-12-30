package cn.flc.bk.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PART = 384

private fun String.parts() = (length + PART - 1) / PART

/** A long line can be much taller than Android's layout limit at accessibility sizes.
 * Split only visible text, never the saved source, and keep UTF-16 pairs together.
 */
private fun String.part(number: Int): String {
    fun boundary(i: Int) = when {
        i >= length -> length
        i > 0 && this[i].isLowSurrogate() && this[i - 1].isHighSurrogate() -> i - 1
        else -> i
    }
    return substring(boundary(number * PART), boundary((number + 1) * PART))
}

internal class PreviewPiece(val text: String, val label: String, val heading: String?)

/** A read-only projection of a local version or a prospective edit. Repeated LRC
 * timestamps share their text. Index chunks by row, without expanding long repeats.
 */
internal class LyricVersionPreview private constructor(
    private val book: LyricBook?,
    val id: String?,
    private val version: String?,
    val label: String,
    private val timeline: LyricTimeline,
    val offset: Int,
    val languageReset: Boolean,
    val offsetKey: String? = null,
    private val display: LyricDisplay = LyricDisplay(timeline)
) {
    val draft = id == null
    val inUse = book != null && book.selected == id
    val lines = timeline.rows.size
    private val starts = IntArray(lines + 1)
    val summary: String
    val size get() = starts.last()

    /** Rebuild from the original timestamps so successive calibrations never accumulate.
     * Only a saved version bound to a recording follows changes to its own offset key.
     */
    suspend fun render(settings: LyricSettings): LyricVersionPreview = withContext(Dispatchers.Default) {
        val processed = display.render(settings)
        val calibration = if (offsetKey == null) offset else settings.offset.coerceIn(-500, 500)
        if (processed === timeline && calibration == offset) this@LyricVersionPreview
        else LyricVersionPreview(book, id, version, label, processed, calibration, languageReset, offsetKey, display)
    }

    private fun line(row: Int) = timeline.lines[timeline.rows.sourceAt(row, null)]

    init {
        var words = 0
        var translated = 0
        var readings = 0
        for (i in 0 until lines) {
            val line = line(i)
            if (line.hasKrcTiming) words++
            if (line.translation.isNotEmpty()) translated++
            if (line.reading.isNotEmpty()) readings++
            starts[i + 1] = starts[i] + line.text.parts() + line.translation.parts() + line.reading.parts()
        }
        summary = buildList {
            add("共 $lines 句")
            if (words > 0) add("逐字 $words 句")
            if (translated > 0) add("翻译 $translated 句")
            if (readings > 0) add("音译 $readings 句")
        }.joinToString(" · ")
    }

    /** Resolve a lazy list slot to one paragraph. The time is shown just once per cue. */
    fun piece(index: Int): PreviewPiece {
        require(index in 0 until size)
        val match = starts.binarySearch(index)
        val row = if (match >= 0) match else -match - 2
        val line = line(row)
        val local = index - starts[row]
        val heading = if (local != 0) null else buildString {
            append(timingClock(line.seekMs(offset)))
            if (line.hasKrcTiming) append(" · 逐字")
        }
        val translated = local - line.text.parts()
        val reading = translated - line.translation.parts()
        return when {
            translated < 0 -> PreviewPiece(line.text.part(local), "", heading)
            reading < 0 -> PreviewPiece(line.translation.part(translated), "翻译", heading)
            else -> PreviewPiece(line.reading.part(reading), "音译", heading)
        }
    }

    /** A linked document may change while the preview is open. A newly chosen file,
     * changed book, different recording or draft must not authorize the switch.
     */
    fun confirm(current: LyricBook, linkedVersion: String?): String {
        val target = id ?: throw LyricProblem("请返回编辑器另存草稿")
        checkLyric(book?.matches(current) == true && current.contains(target)) { "版本已变更，请重新打开" }
        val latest = if (target == LINKED_LYRIC) linkedVersion else current.version(target)?.offsetVersion
        checkLyric(version == latest) { "原文件已变更，请返回列表重新预览" }
        return target
    }

    companion object {
        fun saved(
            book: LyricBook, id: String, source: LyricInput, offset: Int = 0, scopedId: String? = null
        ): LyricVersionPreview {
            val version = book.version(id)
            checkLyric(!source.online && id != AUTOMATIC_LYRIC && book.contains(id) &&
                source.version.isNotEmpty() && (id == LINKED_LYRIC || version?.offsetVersion == source.version)) {
                "请重新选择本机歌词版本"
            }
            val timeline = parseLyrics(source.text)
            checkLyric(timeline.rows.size > 0) { "没有可预览的时间标签和正文" }
            val key = scopedId?.let { lyricOffsetKey(it, source.version) }
            return LyricVersionPreview(book, id, source.version, version?.label ?: "原关联文件",
                timeline, offset.coerceIn(-500, 500), version?.languageReset == true, key)
        }

        /** An edit gets its own offset key only on save, so preview starts at zero. */
        fun edited(label: String, base: String, text: String): LyricVersionPreview {
            val (content, reset) = editedLyric(base, text)
            val timeline = checkedLyricText(content).second
            return LyricVersionPreview(null, null, null, lyricLabel(label), timeline, 0, reset)
        }
    }
}
