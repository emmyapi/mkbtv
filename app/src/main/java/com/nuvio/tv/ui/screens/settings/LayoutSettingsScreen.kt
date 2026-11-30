package com.nuvio.tv.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
fun LayoutSettingsScreen(onBackPress: () -> Unit) {
    BackHandler { onBackPress() }
    SettingsStandaloneScaffold(
        title = stringResource(R.string.settings_focused_poster),
        subtitle = stringResource(R.string.settings_focused_poster_description)
    ) {
        FocusedPosterSettingsContent()
    }
}

@Composable
internal fun FocusedPosterSettingsContent(
    initialFocusRequester: FocusRequester? = null,
    viewModel: LayoutSettingsViewModel = hiltViewModel()
) {
    val wide by viewModel.wideFocusedPoster.collectAsStateWithLifecycle(initialValue = null)
    FocusedPosterSettingsPanel(wide, viewModel::setWideFocusedPoster, initialFocusRequester)
}

@Composable
internal fun FocusedPosterSettingsPanel(
    wide: Boolean?,
    onChooseWidth: (Boolean) -> Unit,
    initialFocusRequester: FocusRequester? = null
) {
    val title = stringResource(R.string.settings_poster_width)
    val narrowLabel = stringResource(R.string.settings_poster_narrow)
    val wideLabel = stringResource(R.string.settings_poster_wide)

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.settings_focused_poster),
            subtitle = stringResource(R.string.settings_focused_poster_description)
        )
        SettingsGroupCard {
            SettingsToggleRow(
                title = title,
                subtitle = wide?.let { if (it) wideLabel else narrowLabel },
                checked = wide ?: true,
                onToggle = { wide?.let { onChooseWidth(!it) } },
                modifier = initialFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier
            )
        }
    }
}
