package com.nuvio.tv.ui.screens.player

import androidx.media3.common.text.Cue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SubtitleOcrMusicNoteRepairTest {

    private fun repair(text: String): String = SubtitleOcrMusicNoteRepair.repair(text).toString()

    @Test
    fun restoresNotesAroundLyrics() {
        assertEquals(
            "♪ this boy's too young to be singing ♪",
            repair("j“ this boy's too young to be singing j“")
        )
        assertEquals("♪ Here comes the sun ♪", repair("J“ Here comes the sun J“"))
        assertEquals("♪♪ humming ♪♪", repair("j“j“ humming j“j“"))
        assertEquals("♪ la la ♪ la la ♪", repair("j“ la la j“ la la j“"))
    }

    @Test
    fun restoresNotesThatOnlyStartOrEndTheLyric() {
        assertEquals("♪ this boy's too young\nto be singing ♪", repair("j“ this boy's too young\nto be singing j“"))
        assertEquals("♪ Here comes the sun", repair("J“ Here comes the sun"))
        assertEquals("and I say it's all right ♪", repair("and I say it's all right J“"))
    }

    @Test
    fun restoresNotesInsideMarkupAndDialogue() {
        assertEquals("<i>♪ singing ♪</i>", repair("<i>j“ singing j“</i>"))
        assertEquals("<font color=\"#ffff00\">♪ singing ♪</font>", repair("<font color=\"#ffff00\">j“ singing j“</font>"))
        assertEquals("{\\an8}♪ singing ♪", repair("{\\an8}j“ singing j“"))
        assertEquals("- ♪ la la ♪\n- What's that?", repair("- j“ la la j“\n- What's that?"))
        assertEquals("-♪ la la", repair("-j“ la la"))
    }

    @Test
    fun leavesWordsStartingWithJUnchanged() {
        assertEquals("Jake, jump! jake?", repair("Jake, jump! jake?"))
        assertEquals("♪ Jake, jump ♪", repair("j“ Jake, jump j“"))
        assertEquals("♪ Hey Jude, don't make it bad ♪", repair("J“ Hey Jude, don't make it bad J“"))
    }

    @Test
    fun leavesWordsEndingInJUnchanged() {
        val unchanged = listOf(
            "Han er en lakaj",
            "Han er en lakaj“",
            "„Du er en lakaj“",
            "„Hej“, sagde han.",
            "Nej“ og atter nej“",
            "Vi ses i maj“\ntil sommer",
        )
        unchanged.forEach { assertEquals(it, repair(it)) }
        assertEquals("♪ min lakaj, hej hej ♪", repair("j“ min lakaj, hej hej j“"))
    }

    @Test
    fun leavesQuotedLettersUnchanged() {
        val unchanged = listOf(
            "Han hedder „Agent J“",
            "„Agent J“ er her.",
            "“Agent J“ is here.",
            "He signs his letters \"J“\nand nothing else",
            "They call him J“ for short",
            "AJ“ singing",
            "j“ she said \"hi\" j“",
            "j“ singing along j“.",
        )
        unchanged.forEach { assertEquals(it, repair(it)) }
    }

    @Test
    fun repairsEachEntryOfAWholeFileSeparately() {
        val srt = "1\r\n00:00:01,000 --> 00:00:03,000\r\n<i>j“ this boy's too young\r\nto be singing j“</i>\r\n\r\n" +
            "2\r\n00:00:04,000 --> 00:00:06,000\r\nHan hedder „Agent J“\r\n"
        val expected = "1\r\n00:00:01,000 --> 00:00:03,000\r\n<i>♪ this boy's too young\r\nto be singing ♪</i>\r\n\r\n" +
            "2\r\n00:00:04,000 --> 00:00:06,000\r\nHan hedder „Agent J“\r\n"
        assertEquals(expected, repair(srt))
    }

    @Test
    fun returnsTextWithoutCandidatesAsIs() {
        val clean = "Hello, “world” ♪"
        assertSame(clean, SubtitleOcrMusicNoteRepair.repair(clean))
    }

    @Test
    fun sanitizerRepairsNotesAfterDecodingMojibake() {
        assertEquals("♪ singing ♪", SubtitleMojibakeSanitizer.sanitize("jâ€œ singing jâ€œ").toString())

        val cue = Cue.Builder()
            .setText("j“ this boy's too young to be singing j“")
            .setLine(0.8f, Cue.LINE_TYPE_FRACTION)
            .build()
        val sanitized = SubtitleMojibakeSanitizer.sanitizeCue(cue)
        assertEquals("♪ this boy's too young to be singing ♪", sanitized.text.toString())
        assertEquals(0.8f, sanitized.line, 0.001f)
    }
}
