package com.nuvio.tv.ui.screens.player

import android.text.SpannableString
import android.text.Spanned
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.text.TextOutput

internal object SubtitleSdhFilter {
    private val squareBrackets = Regex("\\[[^]]*][ \\t]*")
    // ">>" marks a speaker change and ">>>" a topic change in CEA-608 style
    // captions, which YouTube carries into its own caption tracks.
    private val speakerChevrons = Regex("[<>]{2,}[ \t]*")
    private val parentheses = Regex(
        "(?:\\((?=[A-Za-z0-9 '#.,\\\"\\\\\\-\\r\\n]*\\))(?![0-9]*\\))[^)]*\\)|" +
            "\uFF08(?=[A-Za-z0-9 '#.,\\\"\\\\\\-\\r\\n]*\uFF09)(?![0-9]*\uFF09)[^\uFF09]*\uFF09)[ \\t]*"
    )
    private val speakerLabel = Regex(
        "(?m)^([ \\t]*-[ \\t]*)?([A-Za-z0-9 ()'#.,]+|\\[[^]\\r\\n]*]):(?=\\s|$)[ \\t]*"
    )
    private val labelWords = Regex("[ \\t]+")

    /** Removes hearing-impaired notes from text cues and keeps the styling of the remaining text. */
    fun filterCues(cues: List<Cue>): List<Cue> = cues.mapNotNull { cue ->
        val text = cue.text ?: return@mapNotNull cue
        val plain = text.toString()
        val filtered = filter(plain) ?: return@mapNotNull null
        if (filtered.text == plain) cue else cue.buildUpon().setText(withSpans(text, filtered)).build()
    }

    internal fun filterPlainText(text: String): String? = filter(text)?.text

    /** Filtered [text] and, for each of its characters, the index it had in the original text. */
    internal class Filtered(val text: String, val origins: IntArray) {

        fun removeAll(ranges: Sequence<IntRange>): Filtered {
            val removed = ranges.filterNot(IntRange::isEmpty).toList()
            if (removed.isEmpty()) return this
            val builder = StringBuilder(text.length)
            val kept = IntArray(text.length)
            var count = 0
            var next = 0
            for (range in removed + listOf(text.length until text.length + 1)) {
                for (index in next until range.first) {
                    builder.append(text[index])
                    kept[count++] = origins[index]
                }
                next = range.last + 1
            }
            return Filtered(builder.toString(), kept.copyOf(count))
        }

        /** Drops lines without words and joins the rest with "\n", like `lines().joinToString("\n")`. */
        fun keepContentLines(): Filtered? {
            val builder = StringBuilder(text.length)
            val kept = IntArray(text.length)
            var count = 0
            var lineStart = 0
            var separatorOrigin = -1
            var first = true
            while (true) {
                var lineEnd = lineStart
                while (lineEnd < text.length && text[lineEnd] != '\n' && text[lineEnd] != '\r') lineEnd++
                if ((lineStart until lineEnd).any { !text[it].isWhitespace() && text[it] != '-' }) {
                    if (!first) {
                        builder.append('\n')
                        kept[count++] = separatorOrigin
                    }
                    for (index in lineStart until lineEnd) {
                        builder.append(text[index])
                        kept[count++] = origins[index]
                    }
                    first = false
                }
                if (lineEnd >= text.length) break
                separatorOrigin = origins[lineEnd]
                val crlf = text[lineEnd] == '\r' && lineEnd + 1 < text.length && text[lineEnd + 1] == '\n'
                lineStart = lineEnd + if (crlf) 2 else 1
            }
            val result = builder.toString()
            return if (result.isBlank()) null else Filtered(result, kept.copyOf(count))
        }
    }

    internal fun filter(text: String): Filtered? {
        var filtered = Filtered(text, IntArray(text.length) { it })
        // Runs before speakerLabel so that ">> NAME:" loses the chevrons first and
        // is then recognised as a speaker label.
        filtered = filtered.removeAll(speakerChevrons.findAll(filtered.text).map { it.range })
        val unlabelled = filtered.text
        filtered = filtered.removeAll(
            speakerLabel.findAll(unlabelled).mapNotNull { match ->
                val textFollows = unlabelled.substring(match.range.last + 1).substringBefore('\n').isNotBlank()
                if (!isSpeakerLabel(match.groupValues[2], textFollows)) return@mapNotNull null
                // The leading dialogue dash stays.
                (match.range.first + (match.groups[1]?.value?.length ?: 0))..match.range.last
            }
        )
        filtered = filtered.removeAll(squareBrackets.findAll(filtered.text).map { it.range })
        filtered = filtered.removeAll(parentheses.findAll(filtered.text).map { it.range })
        return filtered.keepContentLines()
    }

    /** Index of the first filtered character that came from [originalIndex] or later. */
    internal fun firstAtOrAfter(origins: IntArray, originalIndex: Int): Int {
        var low = 0
        var high = origins.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (origins[mid] < originalIndex) low = mid + 1 else high = mid
        }
        return low
    }

    private fun withSpans(original: CharSequence, filtered: Filtered): CharSequence {
        if (original !is Spanned) return filtered.text
        val result = SpannableString(filtered.text)
        for (span in original.getSpans(0, original.length, Any::class.java)) {
            val start = firstAtOrAfter(filtered.origins, original.getSpanStart(span))
            val end = firstAtOrAfter(filtered.origins, original.getSpanEnd(span))
            if (start < end) {
                // Paragraph spans must sit on line starts; those that no longer do are dropped.
                runCatching { result.setSpan(span, start, end, original.getSpanFlags(span)) }
            }
        }
        return result
    }

    /**
     * "JOHN:" and "[John]:" are always labels. A label in normal case only counts when it reads like a name and the
     * line goes on after it ("John: Hello"), so a sentence that ends in a colon ("He said:") stays.
     */
    internal fun isSpeakerLabel(label: String, textFollows: Boolean): Boolean {
        if (label.startsWith("[")) return true
        if (label.none(Char::isLetter)) return false
        if (label.none(Char::isLowerCase)) return true
        if (!textFollows) return false
        val words = label.trim().split(labelWords)
        return words.size <= 3 && words.none { it.first().isLowerCase() }
    }
}

internal class SdhFilteringTextOutput(
    private val delegate: TextOutput,
    private val enabled: () -> Boolean
) : TextOutput {
    override fun onCues(cueGroup: CueGroup) {
        if (!enabled()) {
            delegate.onCues(cueGroup)
            return
        }
        delegate.onCues(
            CueGroup(SubtitleSdhFilter.filterCues(cueGroup.cues), cueGroup.presentationTimeUs)
        )
    }

    @Suppress("DEPRECATION")
    @Deprecated("Uses the deprecated Media3 callback for text outputs.")
    override fun onCues(cues: List<Cue>) {
        delegate.onCues(if (enabled()) SubtitleSdhFilter.filterCues(cues) else cues)
    }
}
