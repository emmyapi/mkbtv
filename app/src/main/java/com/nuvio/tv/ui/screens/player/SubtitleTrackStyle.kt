package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.media3.common.text.Cue
import androidx.media3.common.text.LanguageFeatureSpan
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.data.local.SubtitleStyleSettings
import java.lang.ref.WeakReference

/**
 * Makes every subtitle follow the profile's subtitle style instead of the track's own design.
 *
 * The subtitle view drops all embedded colours, fonts, backgrounds and sizes of text tracks
 * (`setApplyEmbeddedStyles(false)`). Media3 keeps only [LanguageFeatureSpan]s through that step, so
 * italics are carried as [PreservedItalicSpan]. Image subtitles (PGS, VobSub, DVB) are recoloured:
 * their light fill takes the profile's text colour and their dark edge its outline colour.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal object SubtitleTrackStyle {

    fun apply(cue: Cue, style: SubtitleStyleSettings?): Cue {
        val bitmap = cue.bitmap
        if (bitmap != null) {
            if (style == null) return cue
            val recoloured = SubtitleBitmapRecolor.recolor(bitmap, style)
            return if (recoloured === bitmap) cue else cue.buildUpon().setBitmap(recoloured).build()
        }
        return preserveItalics(cue)
    }

    fun preserveItalics(cue: Cue): Cue {
        val text = cue.text as? Spanned ?: return cue
        val styleSpans = text.getSpans(0, text.length, StyleSpan::class.java)
        val italicSpans = styleSpans.filter {
            it !is PreservedItalicSpan && (it.style == Typeface.ITALIC || it.style == Typeface.BOLD_ITALIC)
        }
        if (italicSpans.isEmpty()) return cue
        val copy = SpannableString(text)
        for (span in italicSpans) {
            val start = copy.getSpanStart(span)
            val end = copy.getSpanEnd(span)
            val flags = copy.getSpanFlags(span)
            copy.removeSpan(span)
            if (start in 0 until end) copy.setSpan(PreservedItalicSpan(), start, end, flags)
        }
        return cue.buildUpon().setText(copy).build()
    }
}

/** Italics that survive Media3's removal of embedded styles. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PreservedItalicSpan : StyleSpan(Typeface.ITALIC), LanguageFeatureSpan

internal object SubtitleBitmapRecolor {

    // A cue is delivered again whenever the visible cue list changes; two entries cover that
    // without holding on to full-screen DVB images.
    private const val CACHE_SIZE = 2

    // Faint anti-aliasing pixels do not decide the fill and edge brightness.
    private const val MIN_ALPHA_FOR_RANGE = 64

    // Below this brightness spread the image has one tone, which becomes the text colour.
    private const val MIN_LUMA_SPREAD = 24

    private class Entry(
        val source: WeakReference<Bitmap>,
        val textColor: Int,
        val outlineColor: Int,
        val keepOutline: Boolean,
        val result: Bitmap
    )

    private val recent = ArrayDeque<Entry>()

    /** Returns [source] recoloured for [style]. The same image is converted once per style. */
    @Synchronized
    fun recolor(source: Bitmap, style: SubtitleStyleSettings): Bitmap {
        val textColor = style.textColor
        val outlineColor = style.outlineColor
        val keepOutline = style.outlineEnabled
        recent.firstOrNull {
            it.source.get() === source && it.textColor == textColor &&
                it.outlineColor == outlineColor && it.keepOutline == keepOutline
        }?.let { return it.result }

        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return source
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        recolorPixels(pixels, textColor, outlineColor, keepOutline)
        val result = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)

        if (recent.size >= CACHE_SIZE) recent.removeFirst()
        recent.addLast(Entry(WeakReference(source), textColor, outlineColor, keepOutline, result))
        return result
    }

    /**
     * Recolours unpremultiplied ARGB [pixels] in place. Each visible pixel's brightness, relative to
     * the darkest and lightest pixels of the image, mixes [outlineColor] (darkest) into [textColor]
     * (lightest), so anti-aliased edges stay smooth. Without [keepOutline] the dark edge fades out.
     */
    fun recolorPixels(pixels: IntArray, textColor: Int, outlineColor: Int, keepOutline: Boolean) {
        var minLuma = 255
        var maxLuma = 0
        for (pixel in pixels) {
            if ((pixel ushr 24) < MIN_ALPHA_FOR_RANGE) continue
            val luma = luma(pixel)
            if (luma < minLuma) minLuma = luma
            if (luma > maxLuma) maxLuma = luma
        }
        val spread = maxLuma - minLuma
        val singleTone = spread < MIN_LUMA_SPREAD

        for (index in pixels.indices) {
            val pixel = pixels[index]
            val alpha = pixel ushr 24
            if (alpha == 0) continue
            val weight = if (singleTone) 255 else ((luma(pixel) - minLuma) * 255 / spread).coerceIn(0, 255)
            val red = mix(outlineColor shr 16 and 0xFF, textColor shr 16 and 0xFF, weight)
            val green = mix(outlineColor shr 8 and 0xFF, textColor shr 8 and 0xFF, weight)
            val blue = mix(outlineColor and 0xFF, textColor and 0xFF, weight)
            var outAlpha = alpha * mix(outlineColor ushr 24, textColor ushr 24, weight) / 255
            if (!keepOutline) outAlpha = outAlpha * weight / 255
            pixels[index] = (outAlpha shl 24) or (red shl 16) or (green shl 8) or blue
        }
    }

    private fun luma(pixel: Int): Int =
        ((pixel shr 16 and 0xFF) * 299 + (pixel shr 8 and 0xFF) * 587 + (pixel and 0xFF) * 114) / 1000

    private fun mix(from: Int, to: Int, weight: Int): Int = from + (to - from) * weight / 255
}
