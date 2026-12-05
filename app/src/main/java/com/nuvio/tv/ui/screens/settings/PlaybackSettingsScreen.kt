package com.nuvio.tv.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerPreference
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.launch

@Composable
fun PlaybackSettingsScreen(
    viewModel: PlaybackSettingsViewModel = hiltViewModel(),
    onBackPress: () -> Unit = {}
) {
    BackHandler { onBackPress() }
    SettingsStandaloneScaffold(
        title = stringResource(R.string.settings_playback),
        subtitle = stringResource(R.string.settings_household_playback_description)
    ) {
        PlaybackSettingsContent(viewModel = viewModel)
    }
}

@Composable
internal fun PlaybackSettingsContent(
    viewModel: PlaybackSettingsViewModel = hiltViewModel(),
    initialFocusRequester: FocusRequester? = null
) {
    val playerSettings by viewModel.playerSettings.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    val onUpdate: PlaybackSettingsUpdate = remember(viewModel, scope) {
        { block -> scope.launch { viewModel.block() } }
    }

    PlaybackSettingsPanel(playerSettings, onUpdate, initialFocusRequester)
}

@Composable
internal fun PlaybackSettingsPanel(
    playerSettings: PlayerSettings?,
    onUpdate: PlaybackSettingsUpdate,
    initialFocusRequester: FocusRequester? = null
) {
    var openDialog by remember { mutableStateOf<PlaybackDialog?>(null) }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.settings_playback),
            subtitle = stringResource(R.string.settings_household_playback_description)
        )
        val settings = playerSettings ?: return@Column
        val internalPlayer = settings.playerPreference != PlayerPreference.EXTERNAL
        val style = settings.subtitleStyle
        SettingsGroupCard {
            SettingsToggleRow(
                title = stringResource(R.string.essential_autoplay_next_episode),
                subtitle = stringResource(R.string.essential_autoplay_next_episode_subtitle),
                checked = settings.streamAutoPlayNextEpisodeEnabled,
                onToggle = { onUpdate { setStreamAutoPlayNextEpisodeEnabled(!settings.streamAutoPlayNextEpisodeEnabled) } },
                modifier = initialFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier
            )
            SettingsActionRow(
                title = stringResource(R.string.essential_audio_language),
                subtitle = null,
                value = audioLanguageLabel(settings.preferredAudioLanguage),
                enabled = internalPlayer,
                onClick = { openDialog = PlaybackDialog.AUDIO_LANGUAGE }
            )
            SettingsActionRow(
                title = stringResource(R.string.essential_subtitle_language),
                subtitle = null,
                value = subtitleLanguageLabel(style),
                enabled = internalPlayer || settings.externalPlayerForwardSubtitles,
                onClick = { openDialog = PlaybackDialog.SUBTITLE_LANGUAGE }
            )
            SettingsToggleRow(
                title = stringResource(R.string.sub_use_forced_subtitles),
                subtitle = stringResource(R.string.sub_use_forced_subtitles_desc),
                checked = style.useForcedSubtitles,
                enabled = internalPlayer,
                onToggle = { onUpdate { setUseForcedSubtitles(!style.useForcedSubtitles) } }
            )
            SliderSettingsItem(
                title = stringResource(R.string.settings_subtitle_size),
                value = style.size,
                valueText = "${style.size}%",
                minValue = 50,
                maxValue = 200,
                step = 10,
                enabled = internalPlayer,
                onValueChange = { size -> onUpdate { setSubtitleSize(size) } }
            )
        }
        TorBoxCdnSettingsCard()
        AudioSettingsDialogs(openDialog, settings, onUpdate, onDismiss = { openDialog = null })
        SubtitleSettingsDialogs(openDialog, settings, onUpdate, onDismiss = { openDialog = null })
    }
}
