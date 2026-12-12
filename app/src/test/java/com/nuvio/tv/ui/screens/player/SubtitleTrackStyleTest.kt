package com.nuvio.tv.ui.screens.player

import androidx.media3.common.text.Cue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTrackStyleTest {

    private val square = "m 0 0 l 100 0 100 100 0 100"

    private fun cue(text: String) = Cue.Builder().setText(text).build()

    @Test
    fun assDrawingCommandsAreRecognised() {
        assertTrue(AssDrawingFilter.isDrawing(square))
        assertTrue(AssDrawingFilter.isDrawing("  m 10.5 -3 b 20 30 40 50 60 70 "))
        assertFalse(AssDrawingFilter.isDrawing("m 0 0"))
        assertFalse(AssDrawingFilter.isDrawing("min 0 0 1 1"))
        assertFalse(AssDrawingFilter.isDrawing("m 2 3 meters 4 5"))
        assertFalse(AssDrawingFilter.isDrawing("Meet me at 10 20 30 40"))
    }

    @Test
    fun drawingLinesAreRemovedAndTheTextStays() {
        assertEquals("Hello", SubtitleTrackStyle.prepareText(cue("Hello\n$square"))!!.text.toString())
        assertEquals("Hello", SubtitleTrackStyle.prepareText(cue("$square\nHello"))!!.text.toString())
        assertEquals(
            "Hello\nthere",
            SubtitleTrackStyle.prepareText(cue("Hello\n$square\n$square\nthere"))!!.text.toString()
        )
    }

    @Test
    fun aCueOfOnlyDrawingsIsDropped() {
        assertNull(SubtitleTrackStyle.prepareText(cue(square)))
        assertNull(SubtitleTrackStyle.prepareText(cue("$square\nm 0 0 l 5 5 6 6")))
    }

    @Test
    fun ordinaryTextIsLeftAlone() {
        val original = cue("Hello\nmeet me at 10")
        assertSame(original, SubtitleTrackStyle.prepareText(original))
    }
}
