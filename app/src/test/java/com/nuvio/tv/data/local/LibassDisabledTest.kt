package com.nuvio.tv.data.local

import org.junit.Assert.assertFalse
import org.junit.Test

class LibassDisabledTest {

    // libass draws an ASS track's own colours and fonts, so it must never replace the profile style.
    @Test
    fun libassIsNeverUsed() {
        assertFalse(PlayerSettings().useLibass)
    }
}
