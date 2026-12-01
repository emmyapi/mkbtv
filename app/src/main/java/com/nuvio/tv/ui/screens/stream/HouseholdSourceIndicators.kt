package com.nuvio.tv.ui.screens.stream

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.sync.HouseholdSource
import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
internal fun HouseholdSourceIndicators(
    stream: Stream,
    pending: HouseholdSource? = null,
    playing: HouseholdSource? = null
) {
    val hints = stream.behaviorHints ?: return
    if (stream.addonName != HOUSEHOLD_ADDON || hints.nuvioFileId == null) return
    val active = playing != null && playing.offerId == hints.nuvioSourceId
    val selected = pending != null && pending.offerId == hints.nuvioSourceId
    val lastPlayed = active || (playing == null && stream.householdMark.played)
    val chosen = if (playing?.explicit == true) active else stream.householdMark.chosen
    val labels = listOfNotNull(
        when {
            selected -> stringResource(R.string.household_selected)
            active -> stringResource(R.string.household_playing)
            lastPlayed -> stringResource(R.string.household_last_played)
            else -> null
        },
        if (chosen && !lastPlayed) stringResource(R.string.household_chosen) else null,
        if (stream.householdMark.pack && !chosen && !lastPlayed) stringResource(R.string.household_same_pack) else null,
        hints.nuvioBitrateBps?.let { rate ->
            stringResource(R.string.household_measured_rate, rate / 1_000_000.0)
        } ?: stringResource(R.string.household_unknown_rate)
    )
    if (labels.isNotEmpty()) Text(labels.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = NuvioTheme.colors.Primary)
    stream.householdMark.unavailable?.let {
        Text(stringResource(R.string.household_last_missing, it), style = MaterialTheme.typography.labelSmall,
            color = NuvioTheme.colors.TextSecondary)
    }
}
