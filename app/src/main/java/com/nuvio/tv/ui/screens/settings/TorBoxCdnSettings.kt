@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.torbox.TORBOX_CDN_AUTO
import com.nuvio.tv.core.torbox.TorBoxCdnMeasurement
import com.nuvio.tv.core.torbox.TorBoxCdnRegion
import com.nuvio.tv.core.torbox.fastestRegion
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import com.nuvio.tv.ui.theme.NuvioTheme
import java.util.Locale

/** Settings → Playback entry for the TorBox account CDN, served through the TorBox Home guard. */
@Composable
internal fun TorBoxCdnSettingsCard(viewModel: TorBoxCdnViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var dialogOpen by rememberSaveable { mutableStateOf(false) }
    val current = state.current
    SettingsGroupCard(title = stringResource(R.string.torbox_cdn_group)) {
        SettingsActionRow(
            title = stringResource(R.string.torbox_cdn_title),
            subtitle = stringResource(if (state.installed) R.string.torbox_cdn_subtitle else R.string.torbox_cdn_not_installed),
            value = when {
                !state.installed -> null
                current != null -> torBoxCdnLabel(current.selection, current.torboxValue)
                state.loading -> stringResource(R.string.torbox_cdn_loading)
                else -> stringResource(R.string.torbox_cdn_not_available)
            },
            enabled = state.installed,
            onClick = {
                viewModel.refresh()
                dialogOpen = true
            }
        )
    }
    if (dialogOpen && state.installed) {
        TorBoxCdnDialog(
            state = state,
            onSelect = viewModel::select,
            onRunTest = viewModel::runSpeedTest,
            onStopTest = viewModel::cancelSpeedTest,
            onDismiss = {
                viewModel.cancelSpeedTest()
                viewModel.clearMessage()
                dialogOpen = false
            }
        )
    }
}

@Composable
private fun TorBoxCdnDialog(
    state: TorBoxCdnUiState,
    onSelect: (String) -> Unit,
    onRunTest: () -> Unit,
    onStopTest: () -> Unit,
    onDismiss: () -> Unit
) {
    val selected = state.current?.selection
    val serversByRegion = state.servers.associateBy { it.region }
    val options = buildList {
        add(TORBOX_CDN_AUTO)
        addAll(serversByRegion.keys)
        if (selected != null && selected !in this) add(selected)
    }
    val fastest = state.results.fastestRegion()
    val focusRequester = remember { FocusRequester() }
    val initialIndex = options.indexOf(selected).coerceAtLeast(0)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    LaunchedEffect(Unit) { focusRequester.requestFocusAfterFrames() }

    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.torbox_cdn_title),
        subtitle = stringResource(R.string.torbox_cdn_dialog_subtitle),
        width = 640.dp,
        suppressFirstKeyUp = false
    ) {
        TorBoxCdnStatus(state)
        // The list yields height to the buttons below it, which otherwise fall off a 1080p TV screen.
        Box(modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 360.dp)) {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
                contentPadding = PaddingValues(vertical = NuvioTheme.spacing.xs)
            ) {
                itemsIndexed(options, key = { _, region -> region }) { index, region ->
                    val server = serversByRegion[region]
                    TorBoxCdnOptionRow(
                        title = torBoxCdnLabel(region, null),
                        detail = torBoxCdnDetail(
                            closest = server?.closest == true,
                            result = state.results[region],
                            testing = state.testingRegion == region
                        ),
                        trailing = when {
                            state.applying == region -> stringResource(R.string.torbox_cdn_applying)
                            region == fastest -> stringResource(R.string.torbox_cdn_fastest)
                            else -> null
                        },
                        isSelected = region == selected,
                        onClick = { onSelect(region) },
                        modifier = if (index == initialIndex) Modifier.focusRequester(focusRequester) else Modifier
                    )
                }
            }
        }
        SettingsDialogActionRow {
            if (state.testing) {
                SettingsDialogActionButton(text = stringResource(R.string.torbox_cdn_stop_test), onClick = onStopTest, primary = true)
            } else {
                SettingsDialogActionButton(
                    text = stringResource(R.string.torbox_cdn_run_test),
                    onClick = onRunTest,
                    primary = true,
                    enabled = state.applying == null
                )
            }
            SettingsDialogActionButton(text = stringResource(R.string.action_close), onClick = onDismiss)
        }
    }
}

@Composable
private fun TorBoxCdnStatus(state: TorBoxCdnUiState) {
    val (text, color) = when (val message = state.message) {
        is TorBoxCdnMessage.Applied ->
            stringResource(R.string.torbox_cdn_applied, torBoxCdnLabel(message.selection, null)) to NuvioTheme.colors.Success
        is TorBoxCdnMessage.ApplyFailed ->
            stringResource(R.string.torbox_cdn_apply_failed, message.reason) to NuvioTheme.colors.Error
        TorBoxCdnMessage.PlaybackActive ->
            stringResource(R.string.torbox_cdn_playback_active) to NuvioTheme.colors.Error
        null -> when {
            state.applying != null -> stringResource(R.string.torbox_cdn_applying) to NuvioTheme.colors.TextSecondary
            state.stateError != null -> stringResource(R.string.torbox_cdn_state_failed, state.stateError) to NuvioTheme.colors.Error
            state.serversFailed -> stringResource(R.string.torbox_cdn_list_failed) to NuvioTheme.colors.Error
            else -> return
        }
    }
    Text(text = text, style = MaterialTheme.typography.bodyMedium, color = color)
}

@Composable
private fun TorBoxCdnOptionRow(
    title: String,
    detail: String?,
    trailing: String?,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                role = Role.RadioButton
                this.selected = isSelected
            },
        colors = CardDefaults.colors(
            containerColor = if (isSelected) NuvioTheme.colors.FocusBackground else NuvioTheme.colors.BackgroundCard,
            focusedContainerColor = NuvioTheme.colors.FocusBackground
        ),
        shape = CardDefaults.shape(RoundedCornerShape(10.dp)),
        scale = CardDefaults.scale(focusedScale = 1f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(NuvioTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = if (isSelected) NuvioTheme.colors.Primary else NuvioTheme.colors.TextPrimary,
                    style = MaterialTheme.typography.bodyLarge
                )
                if (!detail.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(NuvioTheme.spacing.xxs))
                    Text(text = detail, color = NuvioTheme.colors.TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!trailing.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(NuvioTheme.spacing.md))
                Text(text = trailing, style = MaterialTheme.typography.labelLarge, color = NuvioTheme.colors.Success)
            }
            if (isSelected) {
                Spacer(modifier = Modifier.width(NuvioTheme.spacing.md))
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = NuvioTheme.colors.Primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun torBoxCdnDetail(closest: Boolean, result: TorBoxCdnMeasurement?, testing: Boolean): String? {
    val parts = buildList {
        if (closest) add(stringResource(R.string.torbox_cdn_closest))
        when {
            testing -> add(stringResource(R.string.torbox_cdn_testing))
            result is TorBoxCdnMeasurement.Measured -> add(
                stringResource(
                    R.string.torbox_cdn_result,
                    String.format(Locale.getDefault(), "%.0f", result.mbitPerSecond),
                    result.firstByteMs.toInt()
                )
            )
            result is TorBoxCdnMeasurement.Failed -> add(stringResource(R.string.torbox_cdn_test_failed))
        }
    }
    return parts.joinToString(" · ").ifEmpty { null }
}

@Composable
internal fun torBoxCdnLabel(selection: String?, torboxValue: String?): String = when {
    selection == TORBOX_CDN_AUTO -> stringResource(R.string.torbox_cdn_auto)
    selection == null -> stringResource(R.string.torbox_cdn_unknown, torboxValue.orEmpty())
    else -> when (TorBoxCdnRegion.of(selection)) {
        TorBoxCdnRegion.WNAM -> stringResource(R.string.torbox_cdn_region_wnam)
        TorBoxCdnRegion.ENAM -> stringResource(R.string.torbox_cdn_region_enam)
        TorBoxCdnRegion.CNAM -> stringResource(R.string.torbox_cdn_region_cnam)
        TorBoxCdnRegion.SNAM -> stringResource(R.string.torbox_cdn_region_snam)
        TorBoxCdnRegion.ECAN -> stringResource(R.string.torbox_cdn_region_ecan)
        TorBoxCdnRegion.LATM -> stringResource(R.string.torbox_cdn_region_latm)
        TorBoxCdnRegion.APAC -> stringResource(R.string.torbox_cdn_region_apac)
        TorBoxCdnRegion.SOCE -> stringResource(R.string.torbox_cdn_region_soce)
        TorBoxCdnRegion.INDI -> stringResource(R.string.torbox_cdn_region_indi)
        TorBoxCdnRegion.JAPN -> stringResource(R.string.torbox_cdn_region_japn)
        TorBoxCdnRegion.WEUR -> stringResource(R.string.torbox_cdn_region_weur)
        TorBoxCdnRegion.NEUR -> stringResource(R.string.torbox_cdn_region_neur)
        TorBoxCdnRegion.CEUR -> stringResource(R.string.torbox_cdn_region_ceur)
        TorBoxCdnRegion.SEUR -> stringResource(R.string.torbox_cdn_region_seur)
        TorBoxCdnRegion.NORD -> stringResource(R.string.torbox_cdn_region_nord)
        TorBoxCdnRegion.SLAV -> stringResource(R.string.torbox_cdn_region_slav)
        TorBoxCdnRegion.SAFR -> stringResource(R.string.torbox_cdn_region_safr)
        TorBoxCdnRegion.MEAS -> stringResource(R.string.torbox_cdn_region_meas)
        TorBoxCdnRegion.HARE -> stringResource(R.string.torbox_cdn_region_hare)
        TorBoxCdnRegion.ERTH -> stringResource(R.string.torbox_cdn_region_erth)
        null -> selection.uppercase(Locale.ROOT)
    }
}
