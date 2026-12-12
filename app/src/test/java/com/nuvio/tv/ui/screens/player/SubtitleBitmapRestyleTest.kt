package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import androidx.media3.common.text.Cue
import com.nuvio.tv.data.local.SubtitleStyleSettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test

class SubtitleBitmapRestyleTest {

    private val yellow = 0xFFFFFF00.toInt()
    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()
    private val blue = 0xFF0000FF.toInt()

    @After
    fun tearDown() {
        SubtitleBitmapRestyle.clear()
        unmockkStatic(Bitmap::class)
    }

    private fun coverage(vararg pixels: Int): List<Int> =
        SubtitleBitmapRestyle.fillCoverage(pixels).map { it.toInt() and 0xFF }

    /** A [width] x [height] image, transparent except [color] in columns [x0, x1) and rows [y0, y1). */
    private fun block(width: Int, height: Int, x0: Int, y0: Int, x1: Int, y1: Int, color: Int = white): IntArray =
        IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            if (x in x0 until x1 && y in y0 until y1) color else 0
        }

    @Test
    fun lightFillIsLetterAndDarkEdgeIsNot() {
        assertEquals(listOf(255, 0, 0), coverage(white, black, 0))
    }

    @Test
    fun silverTextWithGreyShadowIsReadAsFillAndEdge() {
        // The tones of the PGS track seen on the living-room TV: #C0C0C0 text, #212121 shadow.
        assertEquals(listOf(255, 0), coverage(0xFFC0C0C0.toInt(), 0xFF212121.toInt()))
    }

    @Test
    fun antiAliasedAndTransparentPixelsArePartlyFill() {
        assertEquals(listOf(255, 0, 128), coverage(white, black, 0xFF808080.toInt()))
        assertEquals(listOf(128, 0), coverage(0x80FFFFFF.toInt(), black))
    }

    @Test
    fun faintPixelsDoNotSetTheBrightnessRange() {
        // A nearly transparent white pixel must not turn the grey fill into a mid tone.
        assertEquals(listOf(255, 0, 32), coverage(0xFF909090.toInt(), black, 0x20FFFFFF))
    }

    @Test
    fun singleToneImageIsAllFill() {
        assertEquals(listOf(255, 255), coverage(0xFFC0C0C0.toInt(), 0xFFC4C4C4.toInt()))
    }

    @Test
    fun baselineSitsAboveDescendersAndDotsJoinTheirLine() {
        val width = 12
        val pixels = IntArray(width * 20)
        fun paint(x: Int, y: Int) { pixels[y * width + x] = white }
        paint(5, 0) // a dot, apart from the letters
        for (y in 2..13) paint(1, y) // an ascender
        for (y in 6..13) for (x in 0..10) paint(x, y) // the x-height
        for (y in 14..17) paint(9, y) // a descender
        val coverage = SubtitleBitmapRestyle.fillCoverage(pixels)
        val lines = SubtitleBitmapRestyle.findLines(coverage, width, 20)
        assertEquals(1, lines.size)
        assertEquals(0, lines[0].top)
        assertEquals(13, lines[0].baseline)
        assertEquals(17, lines[0].bottom)
        assertEquals(0, lines[0].left)
        assertEquals(11, lines[0].right)
    }

    @Test
    fun separateLinesAreFoundApart() {
        val width = 10
        val pixels = block(width, 30, 0, 2, 10, 10)
        block(width, 30, 2, 16, 8, 26).forEachIndexed { index, pixel -> if (pixel != 0) pixels[index] = pixel }
        val lines = SubtitleBitmapRestyle.findLines(SubtitleBitmapRestyle.fillCoverage(pixels), width, 30)
        assertEquals(listOf(2 to 9, 16 to 25), lines.map { it.top to it.baseline })
    }

    @Test
    fun scaleMatchesTheMedianLineToTheProfileCapitals() {
        assertEquals(1.44f, SubtitleBitmapRestyle.scaleFor(listOf(20f, 30f, 25f), 50f), 1e-4f)
        assertEquals(3f, SubtitleBitmapRestyle.scaleFor(listOf(1f), 1000f), 1e-4f)
        assertEquals(0.35f, SubtitleBitmapRestyle.scaleFor(listOf(1000f), 50f), 1e-4f)
        assertEquals(1f, SubtitleBitmapRestyle.scaleFor(emptyList(), 50f), 0f)
    }

    @Test
    fun bottomSubtitleKeepsItsBottomEdgeAndCentre() {
        val frame = SubtitleBitmapRestyle.Frame(0.1f, 0.8f, 0.8f, 0.1f)
        val ink = intArrayOf(100, 20, 700, 80)
        val placed = SubtitleBitmapRestyle.place(frame, 800, 100, ink, ink, 0.5f)
        assertEquals(0.35f, placed.left, 1e-5f)
        assertEquals(0.3f, placed.width, 1e-5f)
        assertEquals(0.88f, placed.top + placed.height, 1e-5f)
        assertEquals(0.03f, placed.height, 1e-5f)
    }

    @Test
    fun topSubtitleKeepsItsTopEdge() {
        val frame = SubtitleBitmapRestyle.Frame(0.1f, 0.05f, 0.8f, 0.1f)
        val ink = intArrayOf(100, 20, 700, 80)
        val placed = SubtitleBitmapRestyle.place(frame, 800, 100, ink, ink, 0.5f)
        assertEquals(0.07f, placed.top, 1e-5f)
        assertEquals(0.5f, placed.left + placed.width / 2f, 1e-5f)
    }

    @Test
    fun frameFollowsTheCueAnchors() {
        val cue = Cue.Builder()
            .setBitmap(mockk(relaxed = true))
            .setPosition(0.5f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
            .setSize(0.4f)
            .setLine(0.9f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_END)
            .setBitmapHeight(0.1f)
            .build()
        val frame = SubtitleBitmapRestyle.frameOf(cue, 400, 100, SubtitleViewport(1600, 900, 40f, 4f))!!
        assertEquals(0.3f, frame.left, 1e-6f)
        assertEquals(0.8f, frame.top, 1e-6f)
        assertEquals(0.4f, frame.width, 1e-6f)
        assertEquals(0.1f, frame.height, 1e-6f)
    }

    private fun analysedBlock(width: Int, height: Int, x0: Int, y0: Int, x1: Int, y1: Int) =
        SubtitleBitmapRestyle.analyse(block(width, height, x0, y0, x1, y1), width, height)

    @Test
    fun lettersTakeTheTextColourWithAnOutlineAroundThem() {
        val analysis = analysedBlock(9, 9, 3, 3, 6, 6)
        val spec = SubtitleBitmapRestyle.RenderSpec(yellow, black, 1.5f, 0, 0f)
        val region = SubtitleBitmapRestyle.regionFor(analysis, spec)
        assertArrayEquals(intArrayOf(0, 0, 9, 9), region)
        val row = SubtitleBitmapRestyle.render(analysis, region, spec).copyOfRange(4 * 9, 5 * 9).toList()
        assertEquals(listOf(0, 0x80000000.toInt(), black, yellow, yellow, yellow, black, 0x80000000.toInt(), 0), row)
    }

    @Test
    fun withoutOutlineOnlyTheLettersAreDrawn() {
        val analysis = analysedBlock(9, 9, 3, 3, 6, 6)
        val spec = SubtitleBitmapRestyle.RenderSpec(yellow, black, 0f, 0, 0f)
        val region = SubtitleBitmapRestyle.regionFor(analysis, spec)
        assertArrayEquals(intArrayOf(2, 2, 7, 7), region)
        val row = SubtitleBitmapRestyle.render(analysis, region, spec).copyOfRange(2 * 5, 3 * 5).toList()
        assertEquals(listOf(0, yellow, yellow, yellow, 0), row)
    }

    @Test
    fun backgroundFillsTheLineBox() {
        val analysis = analysedBlock(20, 20, 5, 6, 10, 12)
        val spec = SubtitleBitmapRestyle.RenderSpec(yellow, black, 0f, blue, 4f)
        val region = SubtitleBitmapRestyle.regionFor(analysis, spec)
        val pixels = SubtitleBitmapRestyle.render(analysis, region, spec)
        fun at(x: Int, y: Int) = pixels[(y - region[1]) * (region[2] - region[0]) + (x - region[0])]
        assertEquals(yellow, at(6, 8))
        assertEquals(blue, at(6, 12)) // under the baseline, inside the line box
        assertEquals(0, at(6, 5)) // above the line box
    }

    @Test
    fun restyledCueIsScaledToTheProfileSizeAndKeepsItsPlace() {
        val width = 400
        val height = 40
        val pixels = block(width, height, 100, 10, 300, 22)
        val source = mockk<Bitmap>()
        every { source.width } returns width
        every { source.height } returns height
        every { source.getPixels(any(), any(), any(), any(), any(), any(), any()) } answers {
            pixels.copyInto(firstArg<IntArray>())
        }
        val drawn = mockk<Bitmap>(relaxed = true)
        mockkStatic(Bitmap::class)
        every { Bitmap.createBitmap(any<IntArray>(), any<Int>(), any<Int>(), any<Bitmap.Config>()) } returns drawn

        val cue = Cue.Builder()
            .setBitmap(source)
            .setPosition(0.25f)
            .setSize(0.5f)
            .setLine(0.85f, Cue.LINE_TYPE_FRACTION)
            .setBitmapHeight(0.1f)
            .build()
        // 2 screen pixels per bitmap pixel: the 12-pixel capitals are 24 px, the profile's 28.8 px.
        val viewport = SubtitleViewport(1600, 900, 40f, 4f)
        val style = SubtitleStyleSettings(textColor = yellow)

        val restyled = SubtitleBitmapRestyle.restyle(cue, style, viewport)

        assertSame(drawn, restyled.bitmap)
        assertEquals(0.347f, restyled.position, 1e-4f)
        assertEquals(0.306f, restyled.size, 1e-4f)
        assertEquals(0.863f, restyled.line, 1e-4f)
        assertEquals(0.048f, restyled.bitmapHeight, 1e-4f)
        assertEquals(Cue.ANCHOR_TYPE_START, restyled.positionAnchor)
        assertEquals(Cue.ANCHOR_TYPE_START, restyled.lineAnchor)

        // The same image again is not converted twice.
        assertNotNull(SubtitleBitmapRestyle.restyle(cue, style, viewport).bitmap)
        io.mockk.verify(exactly = 1) { Bitmap.createBitmap(any<IntArray>(), any<Int>(), any<Int>(), any<Bitmap.Config>()) }
    }
}
