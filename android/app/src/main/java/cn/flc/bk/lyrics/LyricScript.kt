package cn.flc.bk.lyrics

import android.icu.text.BreakIterator
import android.icu.text.Transliterator
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Probe the installed system data off the UI thread. Some builds omit individual ICU transforms. */
internal suspend fun supportedLyricScripts(): Set<String> = withContext(Dispatchers.Default) {
    if (Build.VERSION.SDK_INT >= 29) {
        try {
            IcuScripts.available.keys
        } catch (e: LinkageError) {
            Log.w("LyricDisplay", "system ICU unavailable: " + e.javaClass.simpleName)
            emptySet()
        }
    } else emptySet()
}

@RequiresApi(29)
private object IcuScripts {
    private fun find(example: String, expected: String, vararg ids: String) = ids.firstOrNull { id ->
        try {
            Transliterator.getInstance(id).transliterate(example) == expected
        } catch (_: RuntimeException) {
            // Unknown ICU aliases are expected on some Android variants.
            false
        }
    }

    val available: Map<String, String> by lazy {
        buildMap {
            find("漢語", "汉语", "Traditional-Simplified", "Hant-Hans")?.let { put("simplified", it) }
            find("汉语", "漢語", "Simplified-Traditional", "Hans-Hant")?.let { put("traditional", it) }
        }
    }

    suspend fun convert(source: LyricTimeline, script: String): LyricTimeline {
        val id = available[script] ?: return source
        // Use one converter per conversion, never share a mutable ICU instance between workers.
        val converter = Transliterator.getInstance(id)
        val context = currentCoroutineContext()
        return source.displayCopy(checkActive = { context.ensureActive() }) { converter.transliterate(it) }
    }
}

/** Android 8+ provides the word dictionary independently of the Android 10+ transliterator.
 * A single next() may process an entire CJK run. Bound that work for unusually long lines,
 * look beyond each cut and resume on the last dictionary boundary, never on a timing tag.
 */
private class ChineseWords(private val checkActive: () -> Unit) : LyricWordBreaks {
    private val iterator by lazy { BreakIterator.getWordInstance(Locale.CHINESE) }

    override fun visit(text: String, boundary: (Int) -> Unit) {
        val words = iterator
        var start = 0
        while (start < text.length) {
            checkActive()
            var end = minOf(text.length, start + 4096 + 128)
            if (end < text.length && text[end].isLowSurrogate()) end--
            val stop = if (end == text.length) end else end - 128
            words.setText(text.substring(start, end))
            var last = start
            var at = words.next()
            while (at != BreakIterator.DONE && start + at <= stop) {
                last = start + at
                boundary(last)
                at = words.next()
            }
            if (end == text.length) break
            // A single unbroken Latin word may span more than a window. Advance without
            // inventing a word break, and never present a split surrogate to ICU.
            start = if (last - start >= 2048) last else stop
            if (text[start].isLowSurrogate()) start--
        }
    }
}

/** Missing system dictionaries must not disable masking or retire a valid document. */
private inline fun optionalIcu(operation: () -> LyricTimeline): LyricTimeline? = try {
    operation()
} catch (e: RuntimeException) {
    if (e is CancellationException) throw e
    Log.w("LyricDisplay", "conversion unavailable: " + e.javaClass.simpleName)
    null
} catch (e: LinkageError) {
    Log.w("LyricDisplay", "system ICU unavailable: " + e.javaClass.simpleName)
    null
}

private data class DisplayOptions(val script: String, val segmentLyrics: Boolean, val showProfanity: Boolean)

/** Cache by display policy, never by playback time. The full player can project
 * independent voices without changing the source used by floating lyrics or the editor.
 */
internal class LyricDisplay(
    private val source: LyricTimeline, private val fullScreen: Boolean = false
) {
    private val lock = Mutex()
    private var cached: Pair<DisplayOptions, LyricTimeline>? = null

    suspend fun render(
        script: String, segmentLyrics: Boolean = false, showProfanity: Boolean = false
    ): LyricTimeline {
        val convert = script != "original" && script in lyricScripts
        if (!fullScreen && (!convert || Build.VERSION.SDK_INT < 29) && !segmentLyrics && showProfanity) return source
        val options = DisplayOptions(if (convert) script else "original", segmentLyrics, showProfanity)
        return withContext(Dispatchers.Default) {
            lock.withLock {
                cached?.takeIf { it.first == options }?.let { return@withLock it.second }
                val check = { ensureActive() }
                val original = if (fullScreen) source.fullScreenVoices(check) else source
                val converted = if (convert && Build.VERSION.SDK_INT >= 29) {
                    optionalIcu { IcuScripts.convert(original, script) } ?: original
                } else original
                val spaced = if (segmentLyrics) optionalIcu {
                    converted.processDisplay(ChineseWords(check), showProfanity, check)
                } else null
                val result = spaced ?: converted.processDisplay(null, showProfanity, check)
                ensureActive()
                cached = options to result
                result
            }
        }
    }
}
