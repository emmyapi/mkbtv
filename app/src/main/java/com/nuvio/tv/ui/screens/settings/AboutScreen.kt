package com.nuvio.tv.ui.screens.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
fun AboutScreen(
    onNavigateToLicensesAttributions: () -> Unit = {},
    onBackPress: () -> Unit = {}
) {
    BackHandler { onBackPress() }
    SettingsStandaloneScaffold(
        title = stringResource(R.string.about_title),
        subtitle = stringResource(R.string.launcher_name)
    ) {
        AboutSettingsContent(onNavigateToLicensesAttributions)
    }
}

@Composable
internal fun AboutSettingsContent(
    onNavigateToLicensesAttributions: () -> Unit,
    initialFocusRequester: FocusRequester? = null
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.launcher_name),
            subtitle = stringResource(R.string.about_version, BuildConfig.VERSION_NAME)
        )
        SettingsGroupCard {
            SettingsActionRow(
                title = stringResource(R.string.about_privacy_policy),
                subtitle = stringResource(R.string.about_privacy_policy_subtitle),
                trailingIcon = Icons.Default.OpenInNew,
                modifier = initialFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier,
                onClick = {
                    val policyUri = Uri.parse("https://nuvio.tv/privacy-policy")
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, policyUri))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, policyUri.toString(), Toast.LENGTH_LONG).show()
                    }
                }
            )
            SettingsActionRow(
                title = stringResource(R.string.about_licenses_attributions),
                subtitle = stringResource(R.string.about_licenses_attributions_subtitle),
                trailingIcon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                onClick = onNavigateToLicensesAttributions
            )
        }
    }
}
