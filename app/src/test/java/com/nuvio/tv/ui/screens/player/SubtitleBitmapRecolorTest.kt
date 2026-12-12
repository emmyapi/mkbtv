package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.local.PlayerSettings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SubtitleBitmapRecolorTest {

    private val yellow = 0xFFFFFF00.toInt()
    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    private fun recolor(vararg pixels: Int, text: Int = yellow, outline: Int = black, keepOutline: Boolean = true): IntArray {
        val copy = pixels.copyOf()
        SubtitleBitmapRecolor.recolorPixels(copy, text, outline, keepOutline)
        return copy
    }

    @Test
    fun lightFillTakesTextColourAndDarkEdgeTakesOutlineColour() {
        assertArrayEquals(intArrayOf(yellow, black, 0), recolor(white, black, 0))
    }

    @Test
    fun silverTextWithGreyShadowBecomesYellowWithBlackOutline() {
        // The tones of the PGS track seen on the living-room TV: #C0C0C0 text, #212121 shadow.
        assertArrayEquals(
            intArrayOf(yellow, black),
            recolor(0xFFC0C0C0.toInt(), 0xFF212121.toInt())
        )
    }

    @Test
    fun antiAliasedPixelsMixBothColours() {
        assertArrayEquals(
            intArrayOf(yellow, black, 0xFF808000.toInt()),
            recolor(white, black, 0xFF808080.toInt())
        )
    }

    @Test
    fun keepsTheImageTransparency() {
        assertArrayEquals(
            intArrayOf(0x80FFFF00.toInt(), black, 0x00FFFFFF),
            recolor(0x80FFFFFF.toInt(), black, 0x00FFFFFF)
        )
    }

    @Test
    fun faintPixelsDoNotSetTheBrightnessRange() {
        // A nearly transparent white pixel must not turn the grey fill into a mid tone.
        assertArrayEquals(
            intArrayOf(yellow, black, 0x20FFFF00.toInt()),
            recolor(0xFF909090.toInt(), black, 0x20FFFFFF)
        )
    }

    @Test
    fun colouredTrackTextFollowsTheProfileColour() {
        assertArrayEquals(
            intArrayOf(white, black),
            recolor(0xFFFFFF00.toInt(), black, text = white)
        )
    }

    @Test
    fun singleToneImageBecomesTextColour() {
        assertArrayEquals(intArrayOf(yellow, yellow), recolor(0xFFC0C0C0.toInt(), 0xFFC4C4C4.toInt()))
    }

    @Test
    fun edgeFadesOutWhenOutlineIsOff() {
        assertArrayEquals(
            intArrayOf(yellow, 0x00000000, 0x80808000.toInt()),
            recolor(white, black, 0xFF808080.toInt(), keepOutline = false)
        )
    }

    @Test
    fun libassIsNeverUsed() {
        assertFalse(PlayerSettings().useLibass)
    }
}
