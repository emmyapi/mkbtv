@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
internal fun ServerSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = NuvioTheme.colors.TextPrimary,
        modifier = Modifier.padding(start = NuvioTheme.spacing.sm, top = NuvioTheme.spacing.sm)
    )
}

@Composable
internal fun ServerConnection.statusText(providerName: String, failure: ServerFailure?): String {
    val identity = stringResource(R.string.servers_signed_in_as, providerName, userName)
    return listOfNotNull(identity, statusLabel(failure)).joinToString(" · ")
}

@Composable
private fun ServerConnection.statusLabel(failure: ServerFailure?): String? = when {
    !enabled -> stringResource(R.string.servers_status_disabled)
    failure == ServerFailure.AUTH_REQUIRED -> stringResource(R.string.servers_status_auth)
    failure == ServerFailure.UNREACHABLE -> stringResource(R.string.servers_status_unreachable)
    else -> null
}
