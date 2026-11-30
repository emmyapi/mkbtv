package com.nuvio.tv.ui.screens.search

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.LocalSidebarExpanded
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.localizedContentType
import com.nuvio.tv.ui.util.localizedGenreLabel

internal class BrowseFilterFocus(
    val controlsVisible: Boolean,
    val browsingResults: Boolean,
    val blockFilterFocus: Boolean,
    val keywordModifier: Modifier,
    private val resultGroup: Modifier,
    val showFilters: () -> Unit
) {
    fun gridModifier(state: LazyGridState, isFocused: (LazyGridItemInfo) -> Boolean): Modifier =
        resultGroup.onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            if (browsingResults && !blockFilterFocus && key.action == KeyEvent.ACTION_DOWN &&
                key.keyCode == KeyEvent.KEYCODE_DPAD_UP && key.repeatCount == 0 &&
                state.layoutInfo.visibleItemsInfo.any { it.row == 0 && isFocused(it) }
            ) {
                showFilters()
                true
            } else false
        }
}

@Composable
internal fun rememberBrowseFilterFocus(
    hasResults: Boolean,
    blockFilterFocus: Boolean = false,
    requestInitialFocus: Boolean = true
): BrowseFilterFocus {
    val keywordFocus = remember { FocusRequester() }
    val sidebarFocus = LocalContentFocusRequester.current
    val sidebarExpanded = LocalSidebarExpanded.current
    var gridHasFocus by remember { mutableStateOf(false) }
    var requesting by remember { mutableStateOf(requestInitialFocus && !blockFilterFocus && !sidebarExpanded) }
    val browsing = hasResults && gridHasFocus && !requesting && !sidebarExpanded
    val visible = !hasResults || sidebarExpanded || requesting || (!gridHasFocus && !blockFilterFocus)

    // The last focused poster can disappear after a membership change while its dialog is open.
    val lostFocusedResults = !hasResults && gridHasFocus
    LaunchedEffect(hasResults) {
        if (lostFocusedResults && !sidebarExpanded) requesting = true
    }
    LaunchedEffect(requesting, blockFilterFocus, sidebarExpanded) {
        if (requesting && !blockFilterFocus && !sidebarExpanded) {
            keywordFocus.requestFocusAfterFrames()
            requesting = false
        }
    }
    BackHandler(enabled = browsing && !blockFilterFocus) { requesting = true }

    return BrowseFilterFocus(
        controlsVisible = visible,
        browsingResults = browsing,
        blockFilterFocus = blockFilterFocus,
        keywordModifier = Modifier.focusRequester(sidebarFocus).focusRequester(keywordFocus),
        resultGroup = (if (visible) Modifier else Modifier.focusRequester(sidebarFocus))
            .onFocusChanged { gridHasFocus = it.hasFocus }
            .focusGroup(),
        showFilters = { requesting = true }
    )
}

@Composable
internal fun BrowseFilterToolbar(
    keyword: String,
    focus: BrowseFilterFocus,
    voiceAvailable: Boolean,
    voiceListening: Boolean,
    onEditKeyword: () -> Unit,
    onVoice: () -> Unit,
    onReset: () -> Unit,
    extraActions: (@Composable () -> Unit)? = null
) {
    val scale = ButtonDefaults.scale(focusedScale = 1f)
    val focusable = Modifier.focusProperties { canFocus = !focus.blockFilterFocus }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
    ) {
        val keywordSize = if (extraActions == null) Modifier.weight(1f) else Modifier.width(212.dp)
        Button(
            onClick = onEditKeyword,
            modifier = keywordSize.then(focus.keywordModifier).then(focusable),
            scale = scale
        ) {
            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                if (keyword.isEmpty()) stringResource(R.string.discover_add_keyword)
                else stringResource(R.string.discover_current_keyword, keyword),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (voiceAvailable) {
            Button(onClick = onVoice, modifier = focusable, scale = scale) {
                Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (voiceListening) R.string.discover_voice_listening else R.string.cd_voice_search))
            }
        }
        extraActions?.invoke()
        Button(onClick = onReset, modifier = focusable, scale = scale) {
            Text(stringResource(R.string.discover_reset_filters))
        }
    }
}

@Composable
internal fun RowScope.BrowseFilter(
    title: Int,
    value: String,
    options: List<DiscoverOption>,
    blockFocus: Boolean = false,
    onSelect: (String) -> Unit
) {
    DiscoverDropdownPicker(
        modifier = Modifier.weight(1f),
        title = stringResource(title),
        value = options.firstOrNull { it.value == value }?.label.orEmpty(),
        selectedValue = value,
        options = options,
        onSelect = { onSelect(it.value) },
        blockFocus = blockFocus
    )
}

@Composable
internal fun RowScope.TypeFilter(type: String, blockFocus: Boolean = false, onSelect: (String) -> Unit) {
    BrowseFilter(R.string.discover_filter_type, type, discoverTypes.map {
        DiscoverOption(if (it == DISCOVER_TYPE_ANY) stringResource(R.string.discover_filter_any) else localizedContentType(it), it)
    }, blockFocus, onSelect)
}

@Composable
internal fun RowScope.CatalogFilter(type: String, catalog: String, blockFocus: Boolean = false, onSelect: (String) -> Unit) {
    BrowseFilter(R.string.discover_filter_catalog, catalog,
        DiscoverCatalogOption.entries.filter { it.availableFor(type) }.map { DiscoverOption(stringResource(it.label), it.key) },
        blockFocus, onSelect)
}

@Composable
internal fun RowScope.GenreFilter(genre: String?, blockFocus: Boolean = false, onSelect: (String?) -> Unit) {
    BrowseFilter(R.string.discover_filter_genre, genre.orEmpty(),
        listOf(DiscoverOption(stringResource(R.string.discover_filter_any), "")) +
            discoverGenres.map { DiscoverOption(localizedGenreLabel(it), it) }, blockFocus
    ) { onSelect(it.ifEmpty { null }) }
}

@Composable
internal fun RowScope.WatchFilter(watch: DiscoverWatch, blockFocus: Boolean = false, onSelect: (DiscoverWatch) -> Unit) {
    BrowseFilter(R.string.discover_watch_status, watch.name, DiscoverWatch.entries.map {
        DiscoverOption(stringResource(it.labelResource), it.name)
    }, blockFocus) { onSelect(DiscoverWatch.valueOf(it)) }
}

@Composable
internal fun RowScope.PeriodFilter(period: DiscoverPeriod, blockFocus: Boolean = false, onSelect: (DiscoverPeriod) -> Unit) {
    BrowseFilter(R.string.discover_period, period.name, DiscoverPeriod.entries.map {
        DiscoverOption(stringResource(it.labelResource), it.name)
    }, blockFocus) { onSelect(DiscoverPeriod.valueOf(it)) }
}

@Composable
internal fun RowScope.RatingFilter(rating: Int?, blockFocus: Boolean = false, onSelect: (Int?) -> Unit) {
    BrowseFilter(R.string.discover_min_rating, rating?.toString().orEmpty(),
        listOf(DiscoverOption(stringResource(R.string.discover_filter_any), "")) +
            (1..10).map { DiscoverOption("$it+", it.toString()) }, blockFocus
    ) { onSelect(it.toIntOrNull()) }
}
