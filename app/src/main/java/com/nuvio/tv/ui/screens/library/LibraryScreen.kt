package com.nuvio.tv.ui.screens.library

import com.nuvio.tv.ui.components.currentMovieReleaseBoundary
import com.nuvio.tv.data.repository.cinemaDeadline
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.R
import com.nuvio.tv.data.repository.MovieRelease
import com.nuvio.tv.data.repository.mergeUpdate
import com.nuvio.tv.data.repository.discoverLibraryId
import com.nuvio.tv.data.repository.movieRelease
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.ui.components.EmptyScreenState
import com.nuvio.tv.ui.components.GridContentCard
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.components.PosterCardDefaults
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import com.nuvio.tv.ui.screens.home.HeroBackdropState
import com.nuvio.tv.ui.screens.search.ReleaseWindow
import com.nuvio.tv.ui.screens.search.MovieReleaseLoader
import com.nuvio.tv.ui.screens.search.DiscoverWatch
import com.nuvio.tv.ui.screens.search.rememberBrowseFilterFocus
import com.nuvio.tv.ui.screens.search.rememberVoiceSearch
import com.nuvio.tv.ui.theme.NuvioTheme

private const val KEY_REPEAT_THROTTLE_MS = 80L

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel = hiltViewModel(),
    showBuiltInHeader: Boolean = true,
    openOverview: Boolean = false,
    onOverviewOpened: () -> Unit = {},
    voiceRequest: String? = null,
    onVoiceRequestHandled: () -> Unit = {},
    onNavigateToDetail: (String, String, String?) -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    if (uiState.savedFilters.release != ReleaseWindow.ANY) {
        val deadlines = remember(uiState.allItems, uiState.savedFacts) {
            uiState.allItems.mapNotNull { uiState.savedFacts[it]?.release?.cinemaDeadline }
        }
        val boundary = currentMovieReleaseBoundary(deadlines)
        LaunchedEffect(viewModel, boundary) { viewModel.refreshReleaseWindow(boundary) }
    }
    var showDeleteConfirm by remember(uiState.showManageDialog) { mutableStateOf(false) }
    val filterFocus = rememberBrowseFilterFocus(
        hasResults = uiState.visibleItems.isNotEmpty(),
        blockFilterFocus = uiState.isLoading,
        requestInitialFocus = false
    )
    val gridState = rememberLazyGridState()
    var pendingPrimaryFocus by remember { mutableStateOf(true) }
    var lastFocusedPosterKey by rememberSaveable { mutableStateOf<String?>(null) }
    val playlist = uiState.savedFilters.playlist
    val dataProfile = uiState.dataProfile
    var arranging by remember(dataProfile, playlist, uiState.savedFilters.sort) { mutableStateOf<Pair<String, MetaPreview>?>(null) }
    LaunchedEffect(openOverview) {
        if (openOverview) {
            viewModel.setSavedFilters(SavedLibraryFilters())
            lastFocusedPosterKey = null
            pendingPrimaryFocus = true
            gridState.requestScrollToItem(0)
            onOverviewOpened()
        }
    }
    val (voice, launchVoiceSearch) = rememberVoiceSearch(language = "da-DK") { phrase ->
        gridState.requestScrollToItem(0)
        viewModel.applyVoiceQuery(phrase)
    }
    BackHandler(enabled = voice.listening) { voice.stop() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(voiceRequest, lifecycle, uiState.isLoading) {
        if (voiceRequest == null || uiState.isLoading) return@LaunchedEffect
        lifecycle.withResumed {
            onVoiceRequestHandled()
            gridState.requestScrollToItem(0)
            lastFocusedPosterKey = null
            pendingPrimaryFocus = true
            if (voiceRequest.isEmpty()) {
                if (!voice.listening) launchVoiceSearch()
            } else {
                voice.stop()
                viewModel.applyVoiceQuery(voiceRequest)
            }
        }
    }
    val visibleItemKeys = remember(uiState.visibleItems) {
        uiState.visibleItems.map { "${it.type}:${it.id}" }
    }
    val visibleItemIndexByKey = remember(visibleItemKeys) {
        visibleItemKeys.withIndex().associate { (index, key) -> key to index }
    }
    val posterFocusRequesters = remember(visibleItemKeys) {
        visibleItemKeys.associateWith { FocusRequester() }
    }
    val posterCardStyle = PosterCardDefaults.Style.copy(
        width = uiState.posterCardWidthDp.dp,
        height = (uiState.posterCardWidthDp * 3 / 2).dp,
        cornerRadius = uiState.posterCardCornerRadiusDp.dp
    )

    val badgeProfile by viewModel.movieBadgeProfile.collectAsState(initial = null)
    val profile = uiState.dataProfile?.takeIf { it == badgeProfile }
    val liveBadges = remember(profile) { mutableStateMapOf<String, MovieRelease>() }
    val lookupVisibleBadges = uiState.savedFilters.watch == DiscoverWatch.ANY && uiState.savedFilters.release == ReleaseWindow.ANY
    val movieIds by rememberUpdatedState(remember(uiState.visibleItems) {
        buildMap {
            for (entry in uiState.visibleItems) {
                val id = entry.discoverLibraryId() ?: continue
                if (id.type == "movie" && (id.id.startsWith("tt") || id.id.startsWith("tmdb:"))) {
                    put("${entry.type}:${entry.id}", id.id)
                }
            }
        }
    })
    LaunchedEffect(viewModel, profile, lookupVisibleBadges, gridState) {
        if (profile == null || !lookupVisibleBadges) return@LaunchedEffect
        val loader = MovieReleaseLoader(this, viewModel::lookupMovieBadges, publish = { _, updates ->
            for ((id, update) in updates) liveBadges[id] = liveBadges[id]?.mergeUpdate(update) ?: update
        })
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.mapNotNull { movieIds[it.key as? String] } }
            .collect { ids -> loader.request(profile, ids.asSequence()) }
    }
    val hasNotice = uiState.indexLoading || uiState.indexUnavailable || uiState.incompleteCatalog
    LaunchedEffect(uiState.isLoading, pendingPrimaryFocus, openOverview) {
        if (uiState.isLoading) {
            pendingPrimaryFocus = true
            return@LaunchedEffect
        }
        if (!pendingPrimaryFocus) return@LaunchedEffect
        val restoreKey = lastFocusedPosterKey
        val index = visibleItemIndexByKey[restoreKey]
        val requester = posterFocusRequesters[restoreKey]
        if (index != null && requester != null) {
            if (gridState.layoutInfo.visibleItemsInfo.none { it.key == restoreKey }) {
                gridState.scrollToItem(index)
            }
            if (!requester.requestFocusAfterFrames()) filterFocus.showFilters()
        } else {
            filterFocus.showFilters()
        }
        pendingPrimaryFocus = false
    }

    if (uiState.isLoading) {
        val loadingFocusRequester = remember { FocusRequester() }
        val loadingLabel = stringResource(R.string.library_syncing_library)
        LaunchedEffect(uiState.isLoading) {
            loadingFocusRequester.requestFocus()
        }

        Box(
            modifier = Modifier
                .fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(loadingFocusRequester)
                    .semantics { contentDescription = loadingLabel }
                    .focusable()
            )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                LoadingIndicator()
                Text(
                    text = stringResource(R.string.library_syncing_library),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioTheme.colors.TextSecondary
                )
            }
        }
        return
    }

    val lastKeyRepeatTime = remember { longArrayOf(0L) }

    val globalLandscape = com.nuvio.tv.ui.components.LocalLandscapePosterMode.current

    Column(
        Modifier.fillMaxSize().background(NuvioTheme.colors.Background)
            .padding(top = NuvioTheme.spacing.xl),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = NuvioTheme.spacing.xxxl),
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.library_title),
                style = MaterialTheme.typography.headlineMedium,
                color = if (showBuiltInHeader) NuvioTheme.colors.TextPrimary else Color.Transparent,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.5.sp
            )
            if (filterFocus.controlsVisible) {
                SavedLibraryControls(
                    uiState, onChange = {
                        gridState.requestScrollToItem(0)
                        viewModel.setSavedFilters(it)
                    },
                    focus = filterFocus,
                    voiceAvailable = voice.available, voiceListening = voice.listening,
                    onVoice = launchVoiceSearch, stopVoice = voice::stop,
                    onCreate = {
                        viewModel.onOpenManageLists()
                        viewModel.onStartCreateList()
                    },
                    onManage = viewModel::onOpenManageLists
                )
            }
            if (hasNotice) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (uiState.indexLoading) R.string.library_checking_index else R.string.library_index_unavailable))
                    if (uiState.indexUnavailable || uiState.incompleteCatalog) Button(onClick = viewModel::retrySavedIndex) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(
                minSize = if (globalLandscape) posterCardStyle.height else posterCardStyle.width
            ),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .then(filterFocus.gridModifier(gridState) { it.key == lastFocusedPosterKey })
                .focusRestorer()
                .onPreviewKeyEvent { event ->
                    val native = event.nativeKeyEvent
                    if (native.action == AndroidKeyEvent.ACTION_DOWN && native.repeatCount > 0) {
                        val now = System.currentTimeMillis()
                        if (now - lastKeyRepeatTime[0] < KEY_REPEAT_THROTTLE_MS) {
                            return@onPreviewKeyEvent true
                        }
                        lastKeyRepeatTime[0] = now
                    }
                    false
                },
            contentPadding = PaddingValues(start = NuvioTheme.spacing.xxxl, end = NuvioTheme.spacing.xxxl, top = NuvioTheme.spacing.sm, bottom = NuvioTheme.spacing.xxl),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg)
        ) {
            if (uiState.visibleItems.isEmpty() && !uiState.indexLoading) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    val filtered = uiState.allItems.isNotEmpty()
                    EmptyScreenState(
                        title = if (filtered) stringResource(R.string.discover_no_matches)
                            else stringResource(R.string.library_empty_local_title, stringResource(R.string.library_type_items)),
                        subtitle = stringResource(if (filtered) R.string.library_try_filters else R.string.library_empty_local_subtitle),
                        icon = Icons.Default.BookmarkBorder
                    )
                }
            }

            items(uiState.visibleItems, key = { "${it.type}:${it.id}" }) { item ->
                val focusKey = "${item.type}:${item.id}"
                val previewForLongPress = remember(item) {
                    val preview = item.toMetaPreview()
                    val poster = preview.poster ?: item.discoverLibraryId()?.id
                        ?.takeIf { it.startsWith("tt") && it.length in 9..14 && BuildConfig.MKBTV_DISCOVERY_ORIGIN.isNotBlank() }
                        ?.let { "${BuildConfig.MKBTV_DISCOVERY_ORIGIN.trimEnd('/')}/poster/$it.jpg" }
                    preview.copy(poster = poster, posterShape = PosterShape.POSTER)
                }
                GridContentCard(
                    item = previewForLongPress,
                    posterCardStyle = posterCardStyle,
                    isWatched = focusKey in uiState.savedWatchedKeys,
                    movieRelease = item.movieRelease(uiState.savedFacts[item],
                        if (lookupVisibleBadges) liveBadges[movieIds[focusKey]] else null),
                    showSeriesBadge = true,
                    resolveSeriesBadge = if (uiState.savedFilters.watch == DiscoverWatch.ANY) viewModel::resolveSeriesBadge else null,
                    focusRequester = posterFocusRequesters[focusKey],
                    showLabel = true,
                    onFocused = {
                        lastFocusedPosterKey = focusKey
                        viewModel.prefetchMetaOnFocus(item.id, item.type)
                    },
                    onClick = {
                        lastFocusedPosterKey = focusKey
                        val backdrop = viewModel.getCachedBackdrop(item.id, item.type)
                        HeroBackdropState.update(backdrop)
                        onNavigateToDetail(item.id, item.type, item.addonBaseUrl)
                    },
                    onLongPress = {
                        lastFocusedPosterKey = focusKey
                        if (dataProfile != null && playlist != null && uiState.savedFilters.sort == SavedLibrarySort.MANUAL) {
                            arranging = focusKey to previewForLongPress
                        } else {
                            viewModel.posterOptions.show(previewForLongPress, item.addonBaseUrl)
                        }
                    }
                )
            }

            item(span = { GridItemSpan(maxLineSpan) }) { Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm)) }
        }
    }

    val target = arranging
    if (target != null && playlist != null && dataProfile != null) {
        val index = visibleItemIndexByKey[target.first]
        if (index == null) {
            LaunchedEffect(target) {
                arranging = null
                pendingPrimaryFocus = true
            }
        } else {
            val item = uiState.visibleItems[index]
            MovePlaylistTitleDialog(
                title = item.name,
                index = index,
                count = uiState.visibleItems.size,
                error = uiState.transientMessage,
                onMove = { up -> viewModel.movePlaylistTitle(dataProfile, playlist, item, up) },
                onMore = {
                    arranging = null
                    viewModel.posterOptions.show(target.second, item.addonBaseUrl)
                },
                onDismiss = {
                    arranging = null
                    lastFocusedPosterKey = target.first
                    pendingPrimaryFocus = true
                }
            )
        }
    }

    if (uiState.showManageDialog && uiState.listManagement != null) {
        ManageListsDialog(
            capabilities = requireNotNull(uiState.listManagement),
            tabs = uiState.listTabs,
            selectedKey = uiState.manageSelectedListKey,
            errorMessage = uiState.errorMessage,
            pending = uiState.pendingOperation,
            onSelect = viewModel::onSelectManageList,
            onCreate = viewModel::onStartCreateList,
            onEdit = viewModel::onStartEditList,
            onMoveUp = viewModel::onMoveSelectedListUp,
            onMoveDown = viewModel::onMoveSelectedListDown,
            onDelete = { showDeleteConfirm = true },
            onDismiss = viewModel::onCloseManageLists
        )
    }

    if (showDeleteConfirm && uiState.showManageDialog) {
        val exclusive = uiState.allItems.count { it.listKeys == setOf(uiState.manageSelectedListKey) }
        ConfirmDeleteDialog(
            message = pluralStringResource(R.plurals.library_playlist_delete_impact, exclusive, exclusive),
            pending = uiState.pendingOperation,
            onConfirm = {
                showDeleteConfirm = false
                viewModel.onDeleteSelectedList()
            },
            onCancel = { showDeleteConfirm = false }
        )
    }

    val listEditor = uiState.listEditorState
    if (listEditor != null && uiState.showManageDialog && uiState.listManagement != null) {
        ListEditorDialog(
            capabilities = requireNotNull(uiState.listManagement),
            state = listEditor,
            pending = uiState.pendingOperation,
            onNameChanged = viewModel::onUpdateEditorName,
            onDescriptionChanged = viewModel::onUpdateEditorDescription,
            onPrivacyChanged = viewModel::onUpdateEditorPrivacy,
            onSave = viewModel::onSubmitEditor,
            onCancel = viewModel::onCancelEditor
        )
    }

    val transientMessage = uiState.transientMessage
    if (!transientMessage.isNullOrBlank()) {
        Box(
            modifier = Modifier
                .fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            Text(
                text = transientMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextPrimary,
                modifier = Modifier
                    .padding(top = NuvioTheme.spacing.xl)
                    .background(NuvioTheme.colors.BackgroundElevated, RoundedCornerShape(10.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            )
        }
    }

    val posterOptionsState by viewModel.posterOptions.state.collectAsState()
    com.nuvio.tv.ui.components.posteroptions.PosterOptionsHost(
        state = posterOptionsState,
        controller = viewModel.posterOptions,
        onNavigateToDetail = { id, type, addonBaseUrl ->
            onNavigateToDetail(id, type, addonBaseUrl.takeIf { it.isNotBlank() })
        }
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ConfirmDeleteDialog(
    message: String,
    pending: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    NuvioDialog(
        onDismiss = onCancel,
        title = stringResource(R.string.library_delete_title),
        subtitle = message,
        width = 420.dp
    ) {
        Button(
            onClick = onConfirm,
            enabled = !pending,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                containerColor = Color(0xFF4A2323),
                contentColor = NuvioTheme.colors.TextPrimary
            )
        ) {
            Text(stringResource(R.string.library_list_delete))
        }
    }
}
