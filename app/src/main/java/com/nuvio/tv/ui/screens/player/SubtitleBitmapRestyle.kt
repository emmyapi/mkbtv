package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import android.util.Log
import android.util.TypedValue
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.data.local.SubtitleStyleSettings
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Where the subtitle view draws image cues, with the profile's text size and outline in pixels. */
internal class SubtitleViewport(
    val widthPx: Int,
    val heightPx: Int,
    val textSizePx: Float,
    val outlineStrokePx: Float
) {
    companion object {
        /** Media3 lays its cue canvas out inside the subtitle view's padding. */
        fun of(view: View, style: SubtitleStyleSettings): SubtitleViewport? {
            val width = view.width - view.paddingLeft - view.paddingRight
            val height = view.height - view.paddingTop - view.paddingBottom
            if (width <= 0 || height <= 0) return null
            val metrics = view.resources.displayMetrics
            val textSizePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                SubtitleTrackStyle.BASE_TEXT_SIZE_SP * style.size / 100f,
                metrics
            )
            // Media3's SubtitlePainter strokes outlines 2 dp wide, centred on the letter edge.
            val outlineStrokePx = Math.round(2f * metrics.densityDpi / 160f).toFloat()
            return SubtitleViewport(width, height, textSizePx, outlineStrokePx)
        }
    }
}

/**
 * Draws image subtitles (PGS, VobSub, DVB) in the profile's subtitle style. The letters keep the
 * track's typeface, but they are scaled to the profile's text size, filled with its text colour and
 * get the outline and background the subtitle view draws around text. The cue stays where the track
 * placed it.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal object SubtitleBitmapRestyle {

    private const val TAG = "SubtitleBitmapRestyle"

    // Roboto's capital and ascender height, as a share of the text size.
    internal const val CAP_HEIGHT_EM = 0.72f

    // Roboto's line box around the baseline, which Media3 fills with the text background.
    private const val LINE_TOP_EM = 0.93f
    private const val LINE_BOTTOM_EM = 0.25f
    private const val BACKGROUND_SIDE_EM = 0.05f

    private const val MIN_SCALE = 0.35f
    private const val MAX_SCALE = 3f
    private const val SCALE_STEP = 0.02f
    private const val PIXEL_STEP = 0.25f
    private const val MIN_OUTLINE_RADIUS = 0.5f
    private const val FALLBACK_OUTLINE_RADIUS = 1.5f

    // Line heights of the last few lines; their median sets the size, so one odd line does not.
    private const val MAX_SAMPLES = 15
    private const val MIN_LINE_HEIGHT = 4

    private const val MAX_ENTRIES = 6
    private const val MAX_CACHE_BYTES = 24L * 1024 * 1024
    private const val MAX_SOURCE_PIXELS = 4_000_000

    // Faint anti-aliasing pixels do not decide the fill and edge brightness.
    private const val MIN_ALPHA_FOR_RANGE = 64

    // Below this brightness spread the image has one tone, which is all letter fill.
    private const val MIN_LUMA_SPREAD = 24

    // A pixel at least half covered by letter fill counts as inside a letter.
    private const val INK = 128

    /** One line of letters: rows [top, bottom], its baseline row and the columns [left, right). */
    internal class InkLine(val top: Int, val baseline: Int, val bottom: Int, val left: Int, val right: Int) {
        val capHeight: Int get() = baseline - top + 1
    }

    /** Letter fill coverage (0-255) of each pixel, the lines it forms and its bounds [x0, y0, x1, y1). */
    internal class Analysis(
        val width: Int,
        val height: Int,
        val coverage: ByteArray,
        val lines: List<InkLine>,
        val ink: IntArray?
    )

    /** A rectangle as shares of the subtitle view's drawing area. */
    internal class Frame(val left: Float, val top: Float, val width: Float, val height: Float)

    /** Colours and sizes in bitmap pixels; [outlineRadius] 0 draws no outline, [emPx] 0 no background. */
    internal data class RenderSpec(
        val textColor: Int,
        val outlineColor: Int,
        val outlineRadius: Float,
        val backgroundColor: Int,
        val emPx: Float
    )

    private class Entry(val source: WeakReference<Bitmap>, val analysis: Analysis) {
        var spec: RenderSpec? = null
        var region: IntArray? = null
        var result: Bitmap? = null

        val bytes: Long
            get() = analysis.coverage.size + (result?.let { it.width.toLong() * it.height * 4 } ?: 0L)
    }

    private val entries = ArrayDeque<Entry>()
    private val capSamples = ArrayDeque<Float>()
    private var trackKey: String? = null

    /** Returns [cue] drawn in [style]. [viewport] is null until the subtitle view is laid out. */
    @Synchronized
    fun restyle(cue: Cue, style: SubtitleStyleSettings, viewport: SubtitleViewport?): Cue {
        val source = cue.bitmap ?: return cue
        return try {
            restyleBitmap(cue, source, style, viewport) ?: cue
        } catch (error: RuntimeException) {
            Log.w(TAG, "Image subtitle shown as the track drew it", error)
            cue
        } catch (error: OutOfMemoryError) {
            entries.clear()
            Log.w(TAG, "Image subtitle shown as the track drew it", error)
            cue
        }
    }

    /** Starts a new size estimate when another subtitle track is selected. */
    @Synchronized
    fun onTracksChanged(tracks: Tracks) {
        val key = selectedTextTrackKey(tracks)
        if (key != trackKey) {
            trackKey = key
            capSamples.clear()
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        capSamples.clear()
        trackKey = null
    }

    private fun restyleBitmap(
        cue: Cue,
        source: Bitmap,
        style: SubtitleStyleSettings,
        viewport: SubtitleViewport?
    ): Cue? {
        val entry = entryFor(source, cue) ?: return null
        val analysis = entry.analysis
        val ink = analysis.ink ?: return null
        val frame = viewport?.let { frameOf(cue, analysis.width, analysis.height, it) }

        val scale: Float
        val spec: RenderSpec
        val region: IntArray
        if (viewport != null && frame != null) {
            scale = scaleFor(capSamples.map { it * viewport.widthPx }, viewport.textSizePx)
            // Screen pixels per bitmap pixel once the bitmap is drawn at its new size.
            val pixelScale = frame.width * viewport.widthPx / analysis.width * scale
            spec = RenderSpec(
                textColor = style.textColor,
                outlineColor = style.outlineColor,
                outlineRadius = if (style.outlineEnabled) {
                    max(MIN_OUTLINE_RADIUS, quantise(viewport.outlineStrokePx / 2f / pixelScale))
                } else {
                    0f
                },
                backgroundColor = style.backgroundColor,
                emPx = quantise(viewport.textSizePx / pixelScale)
            )
            region = regionFor(analysis, spec)
        } else {
            scale = 1f
            spec = RenderSpec(
                textColor = style.textColor,
                outlineColor = style.outlineColor,
                outlineRadius = if (style.outlineEnabled) FALLBACK_OUTLINE_RADIUS else 0f,
                backgroundColor = 0,
                emPx = 0f
            )
            region = intArrayOf(0, 0, analysis.width, analysis.height)
        }

        val bitmap = entry.result?.takeIf { entry.spec == spec && entry.region.contentEquals(region) }
            ?: createBitmap(analysis, region, spec).also {
                entry.spec = spec
                entry.region = region
                entry.result = it
            }
        trimCache()

        val builder = cue.buildUpon().setBitmap(bitmap)
        if (frame != null) {
            val placed = place(frame, analysis.width, analysis.height, ink, region, scale)
            builder.setPosition(placed.left)
                .setPositionAnchor(Cue.ANCHOR_TYPE_START)
                .setLine(placed.top, Cue.LINE_TYPE_FRACTION)
                .setLineAnchor(Cue.ANCHOR_TYPE_START)
                .setSize(placed.width)
                .setBitmapHeight(placed.height)
        }
        return builder.build()
    }

    private fun entryFor(source: Bitmap, cue: Cue): Entry? {
        entries.firstOrNull { it.source.get() === source }?.let { cached ->
            entries.remove(cached)
            entries.addLast(cached)
            return cached
        }
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_SOURCE_PIXELS) return null
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        val analysis = analyse(pixels, width, height)
        if (cue.size != Cue.DIMEN_UNSET && cue.size > 0f) {
            for (line in analysis.lines) {
                capSamples.addLast(line.capHeight * cue.size / width)
                if (capSamples.size > MAX_SAMPLES) capSamples.removeFirst()
            }
        }
        return Entry(WeakReference(source), analysis).also { entries.addLast(it) }
    }

    private fun trimCache() {
        entries.removeAll { it.source.get() == null }
        var bytes = entries.sumOf { it.bytes }
        while (entries.size > MAX_ENTRIES || (bytes > MAX_CACHE_BYTES && entries.size > 1)) {
            bytes -= entries.removeFirst().bytes
        }
    }

    private fun createBitmap(analysis: Analysis, region: IntArray, spec: RenderSpec): Bitmap {
        val pixels = render(analysis, region, spec)
        return Bitmap.createBitmap(pixels, region[2] - region[0], region[3] - region[1], Bitmap.Config.ARGB_8888)
    }

    internal fun analyse(pixels: IntArray, width: Int, height: Int): Analysis {
        val coverage = fillCoverage(pixels)
        var x0 = width
        var y0 = height
        var x1 = 0
        var y1 = 0
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if (coverage[row + x].toInt() == 0) continue
                if (x < x0) x0 = x
                if (x >= x1) x1 = x + 1
                if (y < y0) y0 = y
                y1 = y + 1
            }
        }
        val ink = if (x1 > x0) intArrayOf(x0, y0, x1, y1) else null
        return Analysis(width, height, coverage, findLines(coverage, width, height), ink)
    }

    /**
     * How much of each pixel is letter fill (0-255). Letters are the light tone and their outline or
     * shadow the dark tone, so a pixel's brightness between the darkest and lightest visible pixels
     * decides. An image of one tone is all fill.
     */
    internal fun fillCoverage(pixels: IntArray): ByteArray {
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
        val coverage = ByteArray(pixels.size)
        for (index in pixels.indices) {
            val pixel = pixels[index]
            val alpha = pixel ushr 24
            if (alpha == 0) continue
            val weight = if (singleTone) 255 else ((luma(pixel) - minLuma) * 255 / spread).coerceIn(0, 255)
            coverage[index] = (alpha * weight / 255).toByte()
        }
        return coverage
    }

    /**
     * Finds the text lines. A line's baseline is its last row with at least 40 % of the ink of its
     * fullest row, so descenders fall below it. Dots and accents that stand apart join the line below.
     */
    internal fun findLines(coverage: ByteArray, width: Int, height: Int): List<InkLine> {
        val rowInk = IntArray(height)
        for (y in 0 until height) {
            val row = y * width
            var count = 0
            for (x in 0 until width) if (coverage.at(row + x) >= INK) count++
            rowInk[y] = count
        }
        val bands = ArrayList<IntArray>()
        var y = 0
        while (y < height) {
            if (rowInk[y] == 0) {
                y++
                continue
            }
            val top = y
            while (y < height && rowInk[y] > 0) y++
            bands += intArrayOf(top, y - 1)
        }
        if (bands.isEmpty()) return emptyList()

        val tallest = bands.maxOf { it[1] - it[0] + 1 }
        val merged = ArrayList<IntArray>()
        var pendingTop = -1
        for (band in bands) {
            if ((band[1] - band[0] + 1) * 5 < tallest * 2) {
                if (pendingTop < 0) pendingTop = band[0]
                continue
            }
            merged += intArrayOf(if (pendingTop >= 0) pendingTop else band[0], band[1])
            pendingTop = -1
        }
        if (pendingTop >= 0) {
            if (merged.isEmpty()) merged += intArrayOf(pendingTop, bands.last()[1]) else merged.last()[1] = bands.last()[1]
        }

        val lines = ArrayList<InkLine>(merged.size)
        for ((top, bottom) in merged.map { it[0] to it[1] }) {
            var fullest = 0
            for (row in top..bottom) fullest = max(fullest, rowInk[row])
            var baseline = bottom
            while (baseline > top && rowInk[baseline] * 5 < fullest * 2) baseline--
            var left = width
            var right = 0
            for (row in top..bottom) {
                val offset = row * width
                for (x in 0 until width) {
                    if (coverage.at(offset + x) < INK) continue
                    if (x < left) left = x
                    if (x >= right) right = x + 1
                }
            }
            if (baseline - top + 1 >= MIN_LINE_HEIGHT && right > left) {
                lines += InkLine(top, baseline, bottom, left, right)
            }
        }
        return lines
    }

    /** Scale that gives the track's capitals the height of the profile's, from recent line heights. */
    internal fun scaleFor(capHeightsPx: List<Float>, textSizePx: Float): Float {
        if (capHeightsPx.isEmpty() || textSizePx <= 0f) return 1f
        val median = capHeightsPx.sorted()[capHeightsPx.size / 2]
        if (median <= 0f) return 1f
        val scale = textSizePx * CAP_HEIGHT_EM / median
        return ((scale / SCALE_STEP).roundToInt() * SCALE_STEP).coerceIn(MIN_SCALE, MAX_SCALE)
    }

    /** The cue's bitmap rectangle as Media3's SubtitlePainter lays it out, or null if it has no place. */
    internal fun frameOf(cue: Cue, bitmapWidth: Int, bitmapHeight: Int, viewport: SubtitleViewport): Frame? {
        if (cue.position == Cue.DIMEN_UNSET || cue.line == Cue.DIMEN_UNSET) return null
        if (cue.size == Cue.DIMEN_UNSET || cue.size <= 0f) return null
        val width = cue.size
        val height = if (cue.bitmapHeight != Cue.DIMEN_UNSET) {
            cue.bitmapHeight
        } else {
            width * viewport.widthPx * bitmapHeight / bitmapWidth / viewport.heightPx
        }
        return Frame(
            left = cue.position - anchorShare(cue.positionAnchor, width),
            top = cue.line - anchorShare(cue.lineAnchor, height),
            width = width,
            height = height
        )
    }

    /**
     * Where [region] of the bitmap goes once it is scaled by [scale]. The letters' horizontal centre
     * stays put, and so does their lower edge in the lower half of the picture and their upper edge in
     * the upper half, so the subtitle keeps its place and does not grow over other text there.
     */
    internal fun place(
        frame: Frame,
        bitmapWidth: Int,
        bitmapHeight: Int,
        ink: IntArray,
        region: IntArray,
        scale: Float
    ): Frame {
        val shareX = frame.width / bitmapWidth
        val shareY = frame.height / bitmapHeight
        val anchorX = frame.left + (ink[0] + ink[2]) / 2f * shareX
        val inkTop = frame.top + ink[1] * shareY
        val inkBottom = frame.top + ink[3] * shareY
        val anchorY = if ((inkTop + inkBottom) / 2f >= 0.5f) inkBottom else inkTop
        val width = (region[2] - region[0]) * shareX * scale
        val height = (region[3] - region[1]) * shareY * scale
        var left = anchorX + (frame.left + region[0] * shareX - anchorX) * scale
        var top = anchorY + (frame.top + region[1] * shareY - anchorY) * scale
        if (width <= 1f) left = left.coerceIn(0f, 1f - width)
        if (height <= 1f) top = top.coerceIn(0f, 1f - height)
        return Frame(left, top, width, height)
    }

    /** The letters with room for the outline and background, in bitmap pixels [x0, y0, x1, y1). */
    internal fun regionFor(analysis: Analysis, spec: RenderSpec): IntArray {
        val ink = analysis.ink ?: return intArrayOf(0, 0, analysis.width, analysis.height)
        val margin = if (spec.outlineRadius > 0f) ceil(spec.outlineRadius).toInt() + 1 else 1
        val region = intArrayOf(ink[0] - margin, ink[1] - margin, ink[2] + margin, ink[3] + margin)
        for (box in backgroundBoxes(analysis.lines, spec)) {
            region[0] = min(region[0], floor(box[0]).toInt())
            region[1] = min(region[1], floor(box[1]).toInt())
            region[2] = max(region[2], ceil(box[2]).toInt())
            region[3] = max(region[3], ceil(box[3]).toInt())
        }
        return region
    }

    /** Draws background, outline and letters for [region], as unpremultiplied ARGB pixels. */
    internal fun render(analysis: Analysis, region: IntArray, spec: RenderSpec): IntArray {
        val width = analysis.width
        val height = analysis.height
        val coverage = analysis.coverage
        val outWidth = region[2] - region[0]
        val outHeight = region[3] - region[1]
        val originX = region[0]
        val originY = region[1]

        fun fillAt(x: Int, y: Int): Int =
            if (x in 0 until width && y in 0 until height) coverage.at(y * width + x) else 0

        // Outline: everything within outlineRadius of a letter's edge, anti-aliased by distance.
        val outline = FloatArray(outWidth * outHeight)
        if (spec.outlineRadius > 0f) {
            val reach = ceil(spec.outlineRadius + 1f).toInt()
            val side = reach * 2 + 1
            val kernel = FloatArray(side * side) { index ->
                val dx = index % side - reach
                val dy = index / side - reach
                (spec.outlineRadius + 1f - sqrt((dx * dx + dy * dy).toFloat())).coerceIn(0f, 1f)
            }
            for (y in 0 until height) {
                for (x in 0 until width) {
                    if (fillAt(x, y) < INK) continue
                    val outX = x - originX
                    val outY = y - originY
                    val isEdge = fillAt(x - 1, y) < INK || fillAt(x + 1, y) < INK ||
                        fillAt(x, y - 1) < INK || fillAt(x, y + 1) < INK
                    if (!isEdge) {
                        if (outX in 0 until outWidth && outY in 0 until outHeight) outline[outY * outWidth + outX] = 1f
                        continue
                    }
                    for (ky in 0 until side) {
                        val ty = outY + ky - reach
                        if (ty !in 0 until outHeight) continue
                        for (kx in 0 until side) {
                            val tx = outX + kx - reach
                            if (tx !in 0 until outWidth) continue
                            val value = kernel[ky * side + kx]
                            val index = ty * outWidth + tx
                            if (value > outline[index]) outline[index] = value
                        }
                    }
                }
            }
        }

        val boxes = backgroundBoxes(analysis.lines, spec)
        val pixels = IntArray(outWidth * outHeight)
        val colour = FloatArray(4)
        for (outY in 0 until outHeight) {
            val y = outY + originY
            val centreY = y + 0.5f
            for (outX in 0 until outWidth) {
                val x = outX + originX
                val centreX = x + 0.5f
                val index = outY * outWidth + outX
                colour.fill(0f)
                if (boxes.any { centreX >= it[0] && centreX < it[2] && centreY >= it[1] && centreY < it[3] }) {
                    over(colour, spec.backgroundColor, 1f)
                }
                if (outline[index] > 0f) over(colour, spec.outlineColor, outline[index])
                val fill = fillAt(x, y)
                if (fill > 0) over(colour, spec.textColor, fill / 255f)
                pixels[index] = toArgb(colour)
            }
        }
        return pixels
    }

    private fun backgroundBoxes(lines: List<InkLine>, spec: RenderSpec): List<FloatArray> {
        if (spec.emPx <= 0f || (spec.backgroundColor ushr 24) == 0) return emptyList()
        val side = BACKGROUND_SIDE_EM * spec.emPx
        return lines.map { line ->
            val baseline = line.baseline + 1f
            floatArrayOf(
                line.left - side,
                baseline - LINE_TOP_EM * spec.emPx,
                line.right + side,
                baseline + LINE_BOTTOM_EM * spec.emPx
            )
        }
    }

    /** Paints [color] at [coverage] over the premultiplied [colour] (alpha, red, green, blue). */
    private fun over(colour: FloatArray, color: Int, coverage: Float) {
        val alpha = (color ushr 24) / 255f * coverage
        if (alpha <= 0f) return
        val keep = 1f - alpha
        colour[0] = alpha + colour[0] * keep
        colour[1] = (color shr 16 and 0xFF) / 255f * alpha + colour[1] * keep
        colour[2] = (color shr 8 and 0xFF) / 255f * alpha + colour[2] * keep
        colour[3] = (color and 0xFF) / 255f * alpha + colour[3] * keep
    }

    private fun toArgb(colour: FloatArray): Int {
        val alpha = colour[0]
        val alphaByte = (alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
        if (alphaByte == 0) return 0
        val red = (colour[1] / alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
        val green = (colour[2] / alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
        val blue = (colour[3] / alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (alphaByte shl 24) or (red shl 16) or (green shl 8) or blue
    }

    private fun anchorShare(anchor: Int, extent: Float): Float = when (anchor) {
        Cue.ANCHOR_TYPE_MIDDLE -> extent / 2f
        Cue.ANCHOR_TYPE_END -> extent
        else -> 0f
    }

    private fun quantise(value: Float): Float = (value / PIXEL_STEP).roundToInt() * PIXEL_STEP

    private fun luma(pixel: Int): Int =
        ((pixel shr 16 and 0xFF) * 299 + (pixel shr 8 and 0xFF) * 587 + (pixel and 0xFF) * 114) / 1000

    private fun ByteArray.at(index: Int): Int = this[index].toInt() and 0xFF

    private fun selectedTextTrackKey(tracks: Tracks): String? {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (index in 0 until group.length) {
                if (!group.isTrackSelected(index)) continue
                val format = group.getTrackFormat(index)
                return listOf(format.id, format.sampleMimeType, format.language, format.label).joinToString("|")
            }
        }
        return null
    }
}
