package com.nuvio.tv.ui.screens.player

import android.text.SpannableStringBuilder
import android.text.Spanned

/**
 * Restores music notes that OCR read as `j“` or `J“`.
 *
 * Text tracks converted from image subtitles with Tesseract show `j“ lyrics j“` instead of
 * `♪ lyrics ♪`. Words such as "Jake" never match, because only a lone `j` or `J` directly
 * followed by `“` is a candidate. A block of subtitle text is repaired only when:
 * - each candidate stands alone between spaces, markup or line boundaries;
 * - at least one candidate starts or ends a line, as song notes do;
 * - the block has no other double quotation mark that the `“` could close.
 *
 * A block is a run of non-blank lines: a single cue, or one entry of a whole SRT/VTT file.
 */
internal object SubtitleOcrMusicNoteRepair {

    private const val OCR_QUOTE = '“'
    private const val NOTE = "♪"
    private const val DOUBLE_QUOTES = "\"“”„‟«»"
    private const val DIALOGUE_DASHES = "-–—"

    private class Line(val start: Int, val end: Int)
    private class Run(val start: Int, val end: Int)

    fun repair(text: CharSequence): CharSequence {
        if (!containsCandidate(text)) return text
        val runs = repairableRuns(text)
        if (runs.isEmpty()) return text

        if (text is Spanned) {
            val builder = SpannableStringBuilder(text)
            for (run in runs.asReversed()) {
                builder.replace(run.start, run.end, notesFor(run))
            }
            return builder
        }
        val builder = StringBuilder(text)
        for (run in runs.asReversed()) {
            builder.replace(run.start, run.end, notesFor(run))
        }
        return builder.toString()
    }

    private fun notesFor(run: Run): String = NOTE.repeat((run.end - run.start) / 2)

    private fun containsCandidate(text: CharSequence): Boolean {
        for (index in 1 until text.length) {
            if (text[index] == OCR_QUOTE && isNoteLetter(text[index - 1])) return true
        }
        return false
    }

    private fun repairableRuns(text: CharSequence): List<Run> {
        val result = mutableListOf<Run>()
        val block = mutableListOf<Line>()
        for (line in lines(text)) {
            if (isBlank(text, line)) {
                result += repairableRunsInBlock(text, block)
                block.clear()
            } else {
                block += line
            }
        }
        result += repairableRunsInBlock(text, block)
        return result
    }

    private fun repairableRunsInBlock(text: CharSequence, block: List<Line>): List<Run> {
        if (block.isEmpty()) return emptyList()
        val runs = mutableListOf<Run>()
        var startsOrEndsLine = false
        for (line in block) {
            var index = line.start
            while (index < line.end) {
                val run = standaloneRunAt(text, line, index)
                if (run == null) {
                    val char = text[index]
                    if (char in DOUBLE_QUOTES) return emptyList()
                    // Attribute quotes inside markup, such as <font color="...">, are not text.
                    val tagEnd = if (char == '<' || char == '{') {
                        indexOf(text, if (char == '<') '>' else '}', index + 1, line.end)
                    } else {
                        -1
                    }
                    index = if (tagEnd >= 0) tagEnd + 1 else index + 1
                    continue
                }
                runs += run
                if (isDecoration(text, line.start, run.start, allowDashes = true) ||
                    isDecoration(text, run.end, line.end, allowDashes = false)
                ) {
                    startsOrEndsLine = true
                }
                index = run.end
            }
        }
        return if (startsOrEndsLine) runs else emptyList()
    }

    /** Returns the `j“`/`J“` pairs starting at [index] when they stand alone on [line]. */
    private fun standaloneRunAt(text: CharSequence, line: Line, index: Int): Run? {
        if (index > line.start && !isLeftBoundary(text[index - 1])) return null
        var end = index
        while (end + 1 < line.end && isNoteLetter(text[end]) && text[end + 1] == OCR_QUOTE) {
            end += 2
        }
        if (end == index) return null
        if (end < line.end && !isRightBoundary(text[end])) return null
        return Run(index, end)
    }

    /** True when [from, to) holds only whitespace, markup tags and, optionally, dialogue dashes. */
    private fun isDecoration(text: CharSequence, from: Int, to: Int, allowDashes: Boolean): Boolean {
        var index = from
        while (index < to) {
            val char = text[index]
            index = when {
                char.isWhitespace() -> index + 1
                allowDashes && char in DIALOGUE_DASHES -> index + 1
                char == '<' || char == '{' -> {
                    val close = if (char == '<') '>' else '}'
                    val closeIndex = indexOf(text, close, index + 1, to)
                    if (closeIndex < 0) return false
                    closeIndex + 1
                }
                else -> return false
            }
        }
        return true
    }

    private fun isNoteLetter(char: Char): Boolean = char == 'j' || char == 'J'

    private fun isLeftBoundary(char: Char): Boolean =
        char.isWhitespace() || char == '>' || char == '}' || char in DIALOGUE_DASHES

    private fun isRightBoundary(char: Char): Boolean =
        char.isWhitespace() || char == '<' || char == '{'

    private fun isBlank(text: CharSequence, line: Line): Boolean {
        for (index in line.start until line.end) {
            if (!text[index].isWhitespace()) return false
        }
        return true
    }

    private fun indexOf(text: CharSequence, char: Char, from: Int, to: Int): Int {
        for (index in from until to) {
            if (text[index] == char) return index
        }
        return -1
    }

    /** Lines without their `\n` or `\r\n` terminator. */
    private fun lines(text: CharSequence): List<Line> {
        val lines = mutableListOf<Line>()
        var start = 0
        for (index in text.indices) {
            if (text[index] == '\n') {
                val end = if (index > start && text[index - 1] == '\r') index - 1 else index
                lines += Line(start, end)
                start = index + 1
            }
        }
        lines += Line(start, text.length)
        return lines
    }
}
