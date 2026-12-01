package com.nuvio.tv.ui.screens.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.sync.HouseholdHistoryPage
import com.nuvio.tv.core.sync.formatViewingDuration
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException

@Composable
internal fun HouseholdHistoryDialog(
    subtitle: String,
    load: suspend (String?) -> HouseholdHistoryPage,
    onDismiss: () -> Unit
) {
    var cursors by remember { mutableStateOf(listOf<String?>(null)) }
    val cursor = cursors.last()
    var retry by remember { mutableIntStateOf(0) }
    var page by remember(cursor, retry) { mutableStateOf<HouseholdHistoryPage?>(null) }
    var failed by remember(cursor, retry) { mutableStateOf(false) }
    val close = remember { FocusRequester() }
    val locale = LocalConfiguration.current.locales[0]
    val date = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM, locale) }
    LaunchedEffect(cursor, retry) {
        try {
            page = load(cursor)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    NuvioDialog(onDismiss = onDismiss, title = stringResource(R.string.household_history), subtitle = subtitle,
        width = 575.dp, contentSpacing = 10.dp) {
        LaunchedEffect(Unit) { close.requestFocusAfterFrames() }
        val visible = page
        when {
            failed -> Text(stringResource(R.string.household_history_error))
            visible == null -> Text(stringResource(R.string.household_history_loading))
            visible.history.isEmpty() -> Text(stringResource(R.string.household_history_empty))
            else -> visible.history.forEach { row ->
                Column {
                    val whenSeen = date.format(Date(row.startedAt))
                    val measured = row.activeMs != null && row.uniqueMs != null
                    val whenEnded = date.format(Date(row.updatedAt))
                    Text(if (measured && whenSeen != whenEnded) "$whenSeen – $whenEnded" else whenSeen,
                        style = MaterialTheme.typography.titleSmall, color = NuvioTheme.colors.TextPrimary)
                    val summary = if (row.activeMs != null && row.uniqueMs != null) {
                        stringResource(R.string.household_history_durations,
                            formatViewingDuration(row.activeMs), formatViewingDuration(row.uniqueMs))
                    } else stringResource(when (row.origin) {
                        "manual" -> R.string.household_history_manual
                        "export" -> R.string.household_history_imported
                        "cloud" -> R.string.household_history_cloud
                        else -> R.string.household_history_unmeasured
                    })
                    Text(summary, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onDismiss, modifier = Modifier.focusRequester(close)) { Text(stringResource(R.string.action_close)) }
            if (cursors.size > 1) Button(onClick = { cursors = cursors.dropLast(1) }) {
                Text(stringResource(R.string.household_history_newer))
            }
            visible?.nextCursor?.let { next ->
                Button(onClick = { cursors = cursors + next }) { Text(stringResource(R.string.household_history_older)) }
            }
            if (failed) Button(onClick = { retry++ }) { Text(stringResource(R.string.action_retry)) }
        }
    }
}
