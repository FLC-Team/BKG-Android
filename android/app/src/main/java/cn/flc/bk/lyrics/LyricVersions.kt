package cn.flc.bk.lyrics

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.UUID

internal const val MAX_LYRIC_BYTES = 1024 * 1024
internal const val MAX_LYRIC_VERSIONS = 100
internal const val MAX_LYRIC_BOOK_BYTES = 16 * MAX_LYRIC_BYTES
internal const val AUTOMATIC_LYRIC = ""
internal const val LINKED_LYRIC = "linked"

/** Only our localized messages are suitable for display. A provider exception may contain a private URI. */
internal class LyricProblem(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

internal inline fun checkLyric(condition: Boolean, message: () -> String) {
    if (!condition) throw LyricProblem(message())
}

// Directory lookup hashes large batches of recording IDs. Keep the existing lowercase keys.
@OptIn(ExperimentalStdlibApi::class)
internal fun lyricDigest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

/** A byte digest retains the calibration key of an existing hand-picked file, including GB18030. */
internal fun readLyricFile(
    input: InputStream, readKrc: (ByteArray) -> String? = { uniffi.bk_core.readKrcDocument(it) }
): Pair<String, String> {
    val buffer = ByteArray(8192)
    val output = ByteArrayOutputStream(buffer.size)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        checkLyric(count != 0) { "无法完整读取歌词文件" }
        checkLyric(output.size() + count <= MAX_LYRIC_BYTES) { "单个歌词文件不能超过 1 MiB" }
        output.write(buffer, 0, count)
    }
    val bytes = output.toByteArray()
    if (bytes.size >= 4 && String(bytes, 0, 4, Charsets.US_ASCII) == "krc1") {
        val decoded = readKrc(bytes) ?: throw LyricProblem("KRC 文件无效或不受支持，请选择其他歌词版本")
        return lyricDigest(bytes) to decoded
    }
    val text = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        try {
            charset("GB18030").newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw LyricProblem("请选择 UTF-8 或 GB18030 编码的歌词文本")
        }
    }
    checkLyric(!text.removePrefix("\uFEFF").startsWith("krc1") && '\u0000' !in text) {
        "请选择有效的 LRC 或 KRC 文件"
    }
    return lyricDigest(bytes) to text
}

/** Draft preview and persistence must accept exactly the same text and timing limits. */
internal fun checkedLyricText(text: String): Pair<ByteArray, LyricTimeline> {
    val bytes = text.toByteArray()
    checkLyric(bytes.size <= MAX_LYRIC_BYTES) { "歌词正文超过 1 MiB" }
    checkLyric(bytes.toString(Charsets.UTF_8) == text && '\u0000' !in text &&
        !text.removePrefix("\uFEFF").startsWith("krc1")) { "请保留有效的时间标签和正文" }
    val timeline = parseLyrics(text)
    checkLyric(timeline.lines.isNotEmpty()) { "请保留有效的时间标签和正文" }
    return bytes to timeline
}

private fun String.languageTag() = trimStart().startsWith("[language:", ignoreCase = true)
private fun String.tags(): List<String> = removePrefix("\uFEFF").lineSequence().mapNotNull { raw ->
    val row = raw.trimStart()
    krcTime.find(row)?.let { return@mapNotNull it.value }
    var end = 0
    while (true) end = lrcTime.matchAt(row, end)?.let { it.range.last + 1 } ?: break
    if (end > 0) row.substring(0, end) else null
}.toList()

/** KRC annotations are indexed by source row. Do not reuse unchanged annotations after retiming rows. */
internal fun editedLyric(base: String, draft: String): Pair<String, Boolean> {
    val original = base.removePrefix("\uFEFF").lineSequence().filter { it.languageTag() }.toList()
    if (original.isEmpty()) return draft to false
    val rows = draft.removePrefix("\uFEFF").lineSequence()
    if (rows.filter { it.languageTag() }.toList() != original || base.tags() == draft.tags()) {
        return draft to false
    }
    return rows.filterNot { it.languageTag() }.joinToString("\n") to true
}

internal fun lyricLabel(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
    .filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
    .trim().take(80).dropLastWhile { it.isHighSurrogate() || it.isWhitespace() }.ifEmpty { "未命名歌词" }

/** Byte arrays are never interpolated into UI feedback or logs. The editor always gets an independent string. */
internal class LyricVersion(
    val id: String,
    val label: String,
    val edited: Boolean,
    val languageReset: Boolean,
    val content: ByteArray,
    val onlineId: String = "",
    val firstOnline: Boolean = false
) {
    // The original Android player keyed online offsets by provider ID. Keep that key
    // on the first copy, including after deleting another version of the same source.
    val offsetVersion get() = when {
        onlineId.isEmpty() -> "copy:$id"
        firstOnline -> onlineId
        else -> "online:$onlineId:" + lyricDigest(content)
    }
    fun text() = content.toString(Charsets.UTF_8)
}

internal data class LyricPolicy(
    val enabled: Boolean = true,
    val autoSave: Boolean = true,
    val exactOnly: Boolean = false,
    val autoUpdate: Boolean = true
)

private enum class OnlineDetail { REDUCED, ENRICHED, OTHER }

private fun LyricLine.missingFrom(other: LyricLine) =
    hasKrcTiming && !other.hasKrcTiming || hasSourceWords && !other.hasSourceWords ||
        translation.isNotEmpty() && other.translation.isEmpty() ||
        reading.isNotEmpty() && other.reading.isEmpty()

private fun LyricTimeline.bodyRow(row: Int) = lines[rows.sourceAt(row, null)]

private fun LyricTimeline.completeGroup(row: Int, count: Int, stamp: Long) =
    row + count <= rows.size && bodyRow(row).startMs == stamp && bodyRow(row + count - 1).startMs == stamp &&
        (row == 0 || bodyRow(row - 1).startMs != stamp) &&
        (row + count == rows.size || bodyRow(row + count).startMs != stamp)

/** A fallback can lose its language tag but repeat the exact caption as plain LRC.
 * Only align those rows for comparison, never rewrite either copy or pair other voices.
 */
private fun LyricTimeline.splitOriginal(row: Int, other: LyricTimeline, otherRow: Int): LyricLine? {
    val annotated = other.bodyRow(otherRow)
    if (!annotated.krc || annotated.translation.isEmpty() ||
        !completeGroup(row, 2, annotated.startMs) || !other.completeGroup(otherRow, 1, annotated.startMs)) return null
    val first = bodyRow(row)
    val second = bodyRow(row + 1)
    val original = if (first.krc) first else second
    val caption = if (first.krc) second else first
    return original.takeIf { it.krc && it.translation.isEmpty() && it.text == annotated.text &&
        caption.repeatsTranslationOf(annotated) }
}

/** Compare whole originals only. A fallback may have different timestamps or extra empty
 * markers. Never splice words, translations or readings from one revision onto another.
 */
private fun LyricTimeline.detailComparedTo(previous: LyricTimeline): OnlineDetail {
    var reduced = false
    var enriched = false
    var before = 0
    var after = 0
    while (before < previous.rows.size && after < rows.size) {
        val priorSplit = previous.splitOriginal(before, this, after)
        val newSplit = splitOriginal(after, previous, before)
        val old = priorSplit ?: previous.bodyRow(before)
        val fresh = newSplit ?: bodyRow(after)
        if (old.text != fresh.text) return OnlineDetail.OTHER
        if (old.missingFrom(fresh)) reduced = true
        if (fresh.missingFrom(old)) enriched = true
        before += if (priorSplit == null) 1 else 2
        after += if (newSplit == null) 1 else 2
    }
    if (before != previous.rows.size || after != rows.size) return OnlineDetail.OTHER
    return when {
        reduced -> OnlineDetail.REDUCED
        enriched -> OnlineDetail.ENRICHED
        else -> OnlineDetail.OTHER
    }
}

/** A missing 0.5 index maps directly to the 0.4 selection. No file is created on a read. */
internal data class LyricBook(
    val key: String,
    val linked: Boolean,
    val selected: String = if (linked) LINKED_LYRIC else AUTOMATIC_LYRIC,
    val versions: List<LyricVersion> = emptyList(),
    val revision: String = ""
) {
    fun version(id: String) = versions.firstOrNull { it.id == id }
    val latestOnline get() = versions.lastOrNull { it.onlineId.isNotEmpty() }

    /** Only the automatic slot can change. The editor always selects a fixed, immutable copy. */
    fun online(id: String, text: String, exact: Boolean, policy: LyricPolicy): LyricBook {
        if (!policy.enabled || selected != AUTOMATIC_LYRIC) return this
        val prior = latestOnline
        if (prior == null) {
            if (!policy.autoSave || (policy.exactOnly && !exact)) return this
        } else if (!policy.autoUpdate || prior.onlineId != id) return this
        checkLyric(validOnlineId(id)) { "在线歌词版本编号无效" }
        val (bytes, incoming) = checkedLyricText(text)
        if (prior != null) {
            if (prior.content.contentEquals(bytes)) return this
            val detail = incoming.detailComparedTo(parseLyrics(prior.text()))
            if (detail == OnlineDetail.REDUCED) return this
            val saved = versions.firstOrNull { it.onlineId == id && it.content.contentEquals(bytes) }
            if (saved != null) return if (detail == OnlineDetail.ENRICHED) preferOnline(saved) else this
        }
        return append(LyricVersion(UUID.randomUUID().toString(),
            if (exact) "在线歌词 · 精确匹配" else "在线歌词 · 歌名和歌手匹配",
            false, false, bytes, id, firstOnline = prior == null))
    }

    /** Rotate only this source's slots. Preserve every ID, offset key and hand-picked copy. */
    private fun preferOnline(saved: LyricVersion): LyricBook {
        val order = (versions.filter { it.onlineId == saved.onlineId && it !== saved } + saved).iterator()
        return copy(versions = versions.map { if (it.onlineId == saved.onlineId) order.next() else it })
    }

    fun matches(other: LyricBook) = key == other.key && revision == other.revision && linked == other.linked

    /** Resolve a prepared write against the file read under the publication lock. Only an
     * independent save-as can follow an online refresh. Existing version IDs are immutable.
     */
    fun resolveWrite(before: LyricBook, proposed: LyricBook): LyricBook {
        if (matches(before)) return proposed
        val edit = proposed.versions.lastOrNull()
        val source = before.latestOnline?.onlineId ?: latestOnline?.onlineId
        val savedAs = edit != null && edit.edited && proposed.selected == edit.id &&
            proposed.matches(before) && proposed.versions.size == before.versions.size + 1 &&
            before.versions.indices.all { proposed.versions[it] === before.versions[it] }
        val onlyOnlineUpdated = key == before.key && linked == before.linked &&
            selected == AUTOMATIC_LYRIC && before.selected == AUTOMATIC_LYRIC &&
            versions.size >= before.versions.size && source != null && latestOnline?.id != before.latestOnline?.id &&
            before.versions.withIndex().all { (index, original) ->
                if (original.onlineId == source) versions[index].onlineId == source && version(original.id)?.onlineId == source
                else versions[index].id == original.id
            } &&
            (before.versions.size until versions.size).all { versions[it].onlineId == source }
        checkLyric(savedAs && onlyOnlineUpdated) { "歌词版本已变更，请重新打开" }
        return append(checkNotNull(edit)).select(edit.id)
    }

    fun contains(id: String) = when (id) {
        AUTOMATIC_LYRIC -> true
        LINKED_LYRIC -> linked
        else -> version(id) != null
    }

    fun select(id: String): LyricBook {
        checkLyric(contains(id)) { "版本已变更，请重新打开" }
        return copy(selected = id)
    }

    fun remove(id: String): LyricBook {
        checkLyric(id != AUTOMATIC_LYRIC && contains(id)) { "该版本无法移除" }
        return copy(linked = linked && id != LINKED_LYRIC,
            selected = if (selected == id) AUTOMATIC_LYRIC else selected,
            versions = versions.filterNot { it.id == id })
    }

    /** Identical imports reuse the original copy. Every explicit edit creates a distinct calibration key. */
    fun add(name: String, text: String, editing: Boolean = false, reset: Boolean = false): LyricBook {
        val bytes = checkedLyricText(text).first
        if (!editing) versions.firstOrNull { !it.edited && it.onlineId.isEmpty() && it.content.contentEquals(bytes) }?.let {
            return select(it.id)
        }
        val item = LyricVersion(UUID.randomUUID().toString(), lyricLabel(name), editing, reset, bytes)
        return append(item).select(item.id)
    }

    private fun append(item: LyricVersion): LyricBook {
        checkLyric(versions.size < MAX_LYRIC_VERSIONS) { "此曲目已有 100 个副本，请先移除部分版本" }
        checkLyric(versions.sumOf { it.content.size } + item.content.size <= MAX_LYRIC_BOOK_BYTES) {
            "此曲目的歌词副本总量不能超过 16 MiB"
        }
        return copy(versions = versions + item)
    }
}

internal fun validOnlineId(id: String) = id.length in 1..20 && id.first() != '0' && id.all { it in '0'..'9' }
