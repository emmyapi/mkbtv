package com.nuvio.tv.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Extension
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
internal fun ContentDiscoverySettingsContent(
    onNavigateToAddons: () -> Unit,
    initialFocusRequester: FocusRequester?,
    viewModel: MediaServersViewModel = hiltViewModel()
) {
    val servers by viewModel.uiState.collectAsStateWithLifecycle()
    var openServerId by rememberSaveable { mutableStateOf<String?>(null) }
    var returnToServerId by remember { mutableStateOf<String?>(null) }
    val detailsFocus = remember { FocusRequester() }
    val returnFocus = remember { FocusRequester() }

    val serverId = openServerId
    val closeServer = {
        returnToServerId = openServerId
        openServerId = null
    }
    BackHandler(enabled = serverId != null, onBack = closeServer)
    if (serverId != null) {
        MediaServerSettingsContent(
            connectionId = serverId,
            initialFocusRequester = detailsFocus,
            onOpenServer = { openServerId = it },
            onBack = closeServer,
            viewModel = viewModel
        )
        LaunchedEffect(serverId) { detailsFocus.requestFocusAfterFrames() }
        return
    }

    val returningTo = returnToServerId
    val returningToExistingServer = servers.connections.any { it.id == returningTo }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.settings_sources),
            subtitle = stringResource(R.string.settings_sources_description)
        )
        SettingsGroupCard {
            SettingsActionRow(
                title = stringResource(R.string.addon_title),
                subtitle = stringResource(R.string.settings_content_discovery_addons_subtitle),
                onClick = onNavigateToAddons,
                leadingIcon = Icons.Default.Extension,
                modifier = (initialFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
                    .then(if (returningTo != null && !returningToExistingServer) Modifier.focusRequester(returnFocus) else Modifier)
            )
            servers.connections.forEach { connection ->
                key(connection.id) {
                    SettingsActionRow(
                        title = connection.name,
                        subtitle = connection.statusText(
                            providerName = viewModel.provider(connection)?.displayName ?: connection.providerId,
                            failure = servers.failures[connection.id]
                        ),
                        onClick = { openServerId = connection.id },
                        leadingIcon = Icons.Default.Dns,
                        modifier = if (returningTo == connection.id) Modifier.focusRequester(returnFocus) else Modifier
                    )
                }
            }
        }
    }
    LaunchedEffect(returningTo) {
        if (returningTo != null) {
            returnFocus.requestFocusAfterFrames()
            returnToServerId = null
        }
    }
}
