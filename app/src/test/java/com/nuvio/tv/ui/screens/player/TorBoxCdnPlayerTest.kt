package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TorBoxCdnPlayerTest {
    private val base = "http://192.168.10.102:4301/key"

    @Test fun onlyTorBoxHomePlaybackLinksOfferTheCdnTest() {
        assertTrue(PlayerUiState(torBoxGuardBase = base, currentStreamUrl = "$base/play/token").canTestTorBoxCdn())
        assertFalse(PlayerUiState(torBoxGuardBase = base, currentStreamUrl = "$base/stream/movie/tt1.json").canTestTorBoxCdn())
        assertFalse(PlayerUiState(torBoxGuardBase = base, currentStreamUrl = "https://a.weur.tb-cdn.st/dl/file.mkv").canTestTorBoxCdn())
        assertFalse(PlayerUiState(torBoxGuardBase = base, currentStreamUrl = "${base}other/play/token").canTestTorBoxCdn())
        assertFalse(PlayerUiState(torBoxGuardBase = null, currentStreamUrl = "$base/play/token").canTestTorBoxCdn())
    }
}
