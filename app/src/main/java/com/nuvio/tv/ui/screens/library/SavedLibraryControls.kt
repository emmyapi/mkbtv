package com.nuvio.tv.ui.screens.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.tv.material3.ButtonDefaults
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.localizedTitle
import com.nuvio.tv.ui.screens.search.BrowseFilter
import com.nuvio.tv.ui.screens.search.BrowseFilterFocus
import com.nuvio.tv.ui.screens.search.BrowseFilterToolbar
import com.nuvio.tv.ui.screens.search.CatalogFilter
import com.nuvio.tv.ui.screens.search.GenreFilter
import com.nuvio.tv.ui.screens.search.PeriodFilter
import com.nuvio.tv.ui.screens.search.RatingFilter
import com.nuvio.tv.ui.screens.search.TypeFilter
import com.nuvio.tv.ui.screens.search.WatchFilter
import com.nuvio.tv.ui.screens.search.DiscoverKeywordDialog
import com.nuvio.tv.ui.screens.search.DiscoverOption
import com.nuvio.tv.ui.screens.search.MovieReleasePicker
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
internal fun SavedLibraryControls(
    state: LibraryUiState,
    onChange: (SavedLibraryFilters) -> Unit,
    focus: BrowseFilterFocus,
    voiceAvailable: Boolean,
    voiceListening: Boolean,
    onVoice: () -> Unit,
    stopVoice: () -> Unit,
    onCreate: () -> Unit,
    onManage: () -> Unit
) {
    val filters = state.savedFilters
    val all = stringResource(R.string.discover_all)
    var editingKeyword by rememberSaveable { mutableStateOf(false) }
    if (editingKeyword) {
        DiscoverKeywordDialog(filters.keyword, onDismiss = { editingKeyword = false }) {
            editingKeyword = false
            onChange(filters.copy(keyword = it))
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
        val buttonScale = ButtonDefaults.scale(focusedScale = 1f)
        BrowseFilterToolbar(
            keyword = filters.keyword,
            focus = focus,
            voiceAvailable = voiceAvailable,
            voiceListening = voiceListening,
            onEditKeyword = { stopVoice(); editingKeyword = true },
            onVoice = onVoice,
            onReset = { stopVoice(); onChange(SavedLibraryFilters(playlist = filters.playlist)) }
        ) {
            Button(onClick = { stopVoice(); onCreate() }, scale = buttonScale) {
                Text(stringResource(R.string.library_new_playlist))
            }
            Button(onClick = { stopVoice(); onManage() }, scale = buttonScale) {
                Text(stringResource(R.string.library_manage_playlists))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            BrowseFilter(R.string.library_playlist_filter, filters.playlist.orEmpty(),
                listOf(DiscoverOption(all, "")) + state.listTabs.map { DiscoverOption(it.localizedTitle(), it.key) }
            ) { onChange(filters.copy(playlist = it.ifEmpty { null })) }
            TypeFilter(filters.type) { onChange(filters.withType(it)) }
            CatalogFilter(filters.type, filters.catalog) { onChange(filters.copy(catalog = it)) }
            GenreFilter(filters.genre) { onChange(filters.copy(genre = it)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            WatchFilter(filters.watch) { onChange(filters.copy(watch = it)) }
            PeriodFilter(filters.period) { onChange(filters.copy(period = it)) }
            RatingFilter(filters.minRating) { onChange(filters.copy(minRating = it)) }
            if (filters.type != "series") {
                MovieReleasePicker(filters.release, { onChange(filters.copy(release = it)) }, Modifier.weight(1f))
            }
            BrowseFilter(R.string.discover_sort, filters.sort.name, SavedLibrarySort.entries.filter {
                it != SavedLibrarySort.MANUAL || filters.playlist != null
            }.map {
                DiscoverOption(stringResource(it.label), it.name)
            }) { onChange(filters.copy(sort = SavedLibrarySort.valueOf(it))) }
        }
        if (filters.sort == SavedLibrarySort.MANUAL) {
            Text(stringResource(R.string.library_manual_order_hint), color = NuvioTheme.colors.TextSecondary)
        }
    }
}
