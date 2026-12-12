package com.nuvio.tv.ui.screens.player

import android.graphics.Typeface
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.CharacterStyle
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import androidx.media3.common.text.Cue
import androidx.media3.common.text.LanguageFeatureSpan
import androidx.media3.common.util.UnstableApi

/**
 * Makes text subtitles follow the profile's subtitle style instead of the track's own design.
 *
 * The subtitle view drops every embedded colour, font, background and size
 * (`setApplyEmbeddedStyles(false)`) and keeps only [LanguageFeatureSpan]s. The track's bold, italics,
 * underline and strike-through are therefore carried as such spans, and the cue's own place on screen
 * is left alone. ASS drawing commands, which only libass can draw, are removed so they do not show as
 * text. Image subtitles are handled by [SubtitleBitmapRestyle].
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal object SubtitleTrackStyle {

    /** Subtitle text size at 100 %; the profile's size percentage scales it. */
    const val BASE_TEXT_SIZE_SP = 24f

    /** Returns [cue] ready for the subtitle view, or null when it only held ASS drawings. */
    fun prepareText(cue: Cue): Cue? {
        if (cue.bitmap != null) return cue
        val text = cue.text ?: return cue
        val drawings = AssDrawingFilter.drawingLineRanges(text)
        val withoutDrawings = if (drawings.isEmpty()) {
            cue
        } else {
            val remaining = removeRanges(text, drawings)
            if (remaining.isBlank()) return null
            cue.buildUpon().setText(remaining).build()
        }
        return preserveTextStyles(withoutDrawings)
    }

    /** Replaces the track's bold, italic, underline and strike-through spans with kept copies. */
    fun preserveTextStyles(cue: Cue): Cue {
        val text = cue.text as? Spanned ?: return cue
        var copy: SpannableString? = null
        for (span in text.getSpans(0, text.length, CharacterStyle::class.java)) {
            if (span is LanguageFeatureSpan) continue
            val kept = keptCopyOf(span) ?: continue
            val target = copy ?: SpannableString(text).also { copy = it }
            val start = target.getSpanStart(span)
            val end = target.getSpanEnd(span)
            val flags = target.getSpanFlags(span)
            target.removeSpan(span)
            if (start in 0 until end) target.setSpan(kept, start, end, flags)
        }
        return copy?.let { cue.buildUpon().setText(it).build() } ?: cue
    }

    private fun keptCopyOf(span: CharacterStyle): Any? = when (span) {
        is StyleSpan -> if (span.style != Typeface.NORMAL) PreservedStyleSpan(span.style) else null
        is UnderlineSpan -> PreservedUnderlineSpan()
        is StrikethroughSpan -> PreservedStrikethroughSpan()
        else -> null
    }

    private fun removeRanges(text: CharSequence, ranges: List<IntRange>): CharSequence {
        if (text is Spanned) {
            val builder = SpannableStringBuilder(text)
            for (range in ranges.asReversed()) builder.delete(range.first, range.last + 1)
            return builder
        }
        val builder = StringBuilder(text)
        for (range in ranges.asReversed()) builder.delete(range.first, range.last + 1)
        return builder.toString()
    }
}

/** Track styles that survive Media3's removal of embedded styles. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PreservedStyleSpan(style: Int) : StyleSpan(style), LanguageFeatureSpan

@androidx.annotation.OptIn(UnstableApi::class)
internal class PreservedUnderlineSpan : UnderlineSpan(), LanguageFeatureSpan

@androidx.annotation.OptIn(UnstableApi::class)
internal class PreservedStrikethroughSpan : StrikethroughSpan(), LanguageFeatureSpan

/**
 * Finds ASS vector drawings (`{\p1}m 0 0 l 100 0 100 100`) in cue text. Media3 removes the override
 * tags but keeps the drawing commands, which would otherwise show as a line of letters and numbers.
 */
internal object AssDrawingFilter {

    private val drawing = Regex("m(?:[ \\t]+(?:[mnlbspc]|-?\\d+(?:\\.\\d+)?))+")
    private val number = Regex("-?\\d+(?:\\.\\d+)?")

    // "m 10 20 l 30 40" is the shortest drawing that is more than a moved pen.
    private const val MIN_NUMBERS = 4

    fun isDrawing(line: CharSequence): Boolean {
        val trimmed = line.toString().trim()
        return drawing.matches(trimmed) && number.findAll(trimmed).count() >= MIN_NUMBERS
    }

    /** Ranges of whole drawing lines in [text], each with one line break next to it. */
    fun drawingLineRanges(text: CharSequence): List<IntRange> {
        if ('m' !in text) return emptyList()
        val ranges = ArrayList<IntRange>(0)
        val length = text.length
        var lineStart = 0
        while (true) {
            var lineEnd = lineStart
            while (lineEnd < length && text[lineEnd] != '\n') lineEnd++
            if (isDrawing(text.subSequence(lineStart, lineEnd))) {
                val previousRemoved = ranges.lastOrNull()?.let { it.last + 1 == lineStart } == true
                ranges += when {
                    lineEnd < length -> lineStart until lineEnd + 1
                    lineStart > 0 && !previousRemoved -> lineStart - 1 until lineEnd
                    else -> lineStart until lineEnd
                }
            }
            if (lineEnd >= length) break
            lineStart = lineEnd + 1
        }
        return ranges
    }
}
