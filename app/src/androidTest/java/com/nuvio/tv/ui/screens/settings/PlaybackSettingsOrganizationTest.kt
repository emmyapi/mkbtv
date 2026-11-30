package com.nuvio.tv.ui.screens.settings

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.R
import com.nuvio.tv.data.local.PlayerPreference
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackSettingsOrganizationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun internalPlaybackOffersEpisodeAudioAndSubtitleControls() {
        showPanel(PlayerSettings(playerPreference = PlayerPreference.INTERNAL))

        row(R.string.essential_autoplay_next_episode).assertIsEnabled()
        row(R.string.essential_audio_language).assertIsEnabled()
        row(R.string.essential_subtitle_language).assertIsEnabled()
        row(R.string.sub_use_forced_subtitles).assertIsEnabled()
        row(R.string.settings_subtitle_size).assertExists()
        row(R.string.sub_libass).assertDoesNotExist()
        row(R.string.sub_text_color).assertDoesNotExist()
        row(R.string.audio_decoder_priority).assertDoesNotExist()
        row(R.string.autoplay_stream_selection).assertDoesNotExist()
    }

    @Test
    fun externalPlayersCanReceiveThePreferredSubtitleLanguage() {
        showPanel(PlayerSettings(playerPreference = PlayerPreference.EXTERNAL, externalPlayerForwardSubtitles = true))

        row(R.string.essential_subtitle_language).assertIsEnabled()
        row(R.string.essential_audio_language).assertIsNotEnabled()
        row(R.string.sub_use_forced_subtitles).assertIsNotEnabled()
    }

    private fun showPanel(settings: PlayerSettings) {
        compose.setContent {
            NuvioTheme { PlaybackSettingsPanel(settings, onUpdate = {}) }
        }
    }

    private fun row(label: Int) =
        compose.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext.getString(label))
}
