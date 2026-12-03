@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.nuvio.tv.ui.screens.stream

import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.components.SourceChipItem
import com.nuvio.tv.ui.components.SourceChipStatus
import com.nuvio.tv.ui.screens.player.AddonFilterChips
import com.nuvio.tv.ui.screens.player.focusChip
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Focus entry points for the shared picker and the player's Sources panel. */
internal class StreamSourceOverviewFocusController {
    private var requestFilterAction: ((String?, Boolean) -> Unit)? = null
    private var requestSelectedFilterAction: ((Boolean) -> Unit)? = null
    private var scrollToTopAction: (() -> Unit)? = null

    fun requestFilter(provider: String?, markAsMoved: Boolean = true) {
        requestFilterAction?.invoke(provider, markAsMoved)
    }

    fun requestSelectedFilter(markAsMoved: Boolean = true) {
        requestSelectedFilterAction?.invoke(markAsMoved)
    }

    fun scrollToTop() {
        scrollToTopAction?.invoke()
    }

    internal fun updateActions(
        requestFilter: ((String?, Boolean) -> Unit)?,
        requestSelectedFilter: ((Boolean) -> Unit)?,
        scrollToTop: (() -> Unit)?
    ) {
        requestFilterAction = requestFilter
        requestSelectedFilterAction = requestSelectedFilter
        scrollToTopAction = scrollToTop
    }
}

internal data class StreamSourceOverviewItem(
    val index: Int,
    val key: String,
    val focusRequester: FocusRequester,
    val onFocusChanged: (Boolean) -> Unit,
    val onUpKey: (() -> Unit)?
)

/**
 * Shared filter, state, list, focus and pagination behavior for both stream entry points.
 * Callers provide only route-specific state content and row presentation.
 */
@Composable
internal fun StreamSourceOverview(
    streams: List<Stream>,
    availableProviders: List<String>,
    sourceChips: List<SourceChipItem>,
    selectedProvider: String?,
    isLoading: Boolean,
    error: String?,
    showFilters: Boolean,
    isStillFetching: Boolean,
    onRefresh: () -> Unit,
    onProviderSelected: (String?) -> Unit,
    onExpand: () -> Unit,
    focusController: StreamSourceOverviewFocusController,
    loadingContent: @Composable () -> Unit,
    errorContent: @Composable (String) -> Unit,
    emptyContent: @Composable () -> Unit,
    rowContent: @Composable LazyItemScope.(StreamSourceOverviewItem, Stream) -> Unit,
    modifier: Modifier = Modifier,
    filterRowHeight: Dp? = null,
    resultsSpacing: Dp = 0.dp,
    listVerticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(NuvioTheme.spacing.md),
    listContentPadding: PaddingValues = PaddingValues(
        start = NuvioTheme.spacing.sm,
        end = NuvioTheme.spacing.sm,
        top = NuvioTheme.spacing.sm,
        bottom = NuvioTheme.spacing.xxl
    ),
    firstRowFocusRequester: FocusRequester? = null,
    leadingFocusRequester: FocusRequester? = null,
    leadingFocusKey: Any? = null,
    hasLeadingContent: Boolean = false,
    leadingContent: LazyListScope.() -> Unit = {},
    loadingFooter: Boolean = false,
    initialFocusMoved: Boolean = false,
    waitForInitialFocusUntilLoaded: Boolean = false,
    restoreFocusedStream: Boolean = false,
    restoreStreamIndex: Int = 0,
    onRestoreFocusHandled: () -> Unit = {},
    onFilterRowUp: (() -> Unit)? = null,
    listModifier: Modifier = Modifier,
    stateAlignment: Alignment = Alignment.Center,
    onListFocusChanged: (Boolean) -> Unit = {},
    onRowFocusChanged: (index: Int, key: String, focused: Boolean) -> Unit = {}
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val listState = rememberLazyListState()
    val chipListState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val restoreFocusRequester = remember { FocusRequester() }
    val refreshFocusRequester = remember { FocusRequester() }
    val allFocusRequester = remember { FocusRequester() }
    val providerFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    val visibleSourceChips = remember(sourceChips, availableProviders) {
        sourceChips.filterNot {
            it.name == HOUSEHOLD_ADDON && it.status == SourceChipStatus.SUCCESS &&
                HOUSEHOLD_ADDON !in availableProviders
        }
    }
    val orderedProviders = remember(availableProviders, visibleSourceChips) {
        buildList {
            addAll(availableProviders)
            visibleSourceChips.forEach { if (it.name !in this) add(it.name) }
        }
    }
    val chipFocusRequesters = remember(orderedProviders) {
        providerFocusRequesters.keys.retainAll(orderedProviders.toSet())
        buildList {
            add(refreshFocusRequester)
            add(allFocusRequester)
            orderedProviders.forEach { provider ->
                add(providerFocusRequesters.getOrPut(provider) { FocusRequester() })
            }
        }
    }
    val streamKeys = remember(streams) {
        val seen = mutableMapOf<String, Int>()
        streams.map { stream ->
            val base = stream.stableKey(0)
            val occurrence = seen.getOrDefault(base, 0)
            seen[base] = occurrence + 1
            stream.stableKey(occurrence)
        }
    }
    val firstStreamKey = streamKeys.firstOrNull()
    val streamFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    streamFocusRequesters.keys.retainAll(streamKeys.toSet())
    streamKeys.forEach { key -> streamFocusRequesters.getOrPut(key) { FocusRequester() } }
    var focusedStreamKey by remember { mutableStateOf<String?>(null) }
    var listHasFocus by remember { mutableStateOf(false) }
    var userMovedFromFirstResult by remember { mutableStateOf(initialFocusMoved) }
    var firstResultFocusAssigned by remember { mutableStateOf(initialFocusMoved) }
    var firstStreamFocusRequestId by remember { mutableIntStateOf(0) }
    var focusJob by remember { mutableStateOf<Job?>(null) }
    var filterRowHasFocus by remember { mutableStateOf(false) }
    val lastKeyRepeatDispatchRef = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val restoreTargetIndex = if (restoreFocusedStream) {
        com.nuvio.tv.ui.navigation.sourceSelectionRestoreTarget(restoreStreamIndex, streams.size)
    } else {
        null
    }

    fun requestFilterIndex(index: Int, markAsMoved: Boolean = true) {
        if (index !in chipFocusRequesters.indices) return
        if (markAsMoved) userMovedFromFirstResult = true
        focusJob?.cancel()
        focusJob = scope.launch {
            withFrameNanos { }
            chipListState.focusChip(index, chipFocusRequesters)
        }
    }

    fun filterIndex(provider: String?): Int = when {
        provider == null -> 1
        provider in orderedProviders -> orderedProviders.indexOf(provider) + 2
        else -> 1
    }

    SideEffect {
        focusController.updateActions(
            requestFilter = { provider, markAsMoved ->
                requestFilterIndex(filterIndex(provider), markAsMoved)
            },
            requestSelectedFilter = { markAsMoved ->
                requestFilterIndex(filterIndex(selectedProvider), markAsMoved)
            },
            scrollToTop = { scope.launch { listState.scrollToItem(0) } }
        )
    }
    DisposableEffect(focusController) {
        onDispose { focusController.updateActions(null, null, null) }
    }

    fun selectProviderFromList(provider: String?) {
        val targetIndex = filterIndex(provider)
        userMovedFromFirstResult = true
        focusJob?.cancel()
        focusJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            chipListState.focusChip(targetIndex, chipFocusRequesters)
        }
        onProviderSelected(provider)
    }

    LaunchedEffect(initialFocusMoved) {
        if (initialFocusMoved) {
            userMovedFromFirstResult = true
            firstResultFocusAssigned = true
        }
    }

    LaunchedEffect(selectedProvider) {
        listState.scrollToItem(0)
    }

    // Keep the focused stream visible and restore its focus if incoming results move it.
    var previousStreamKeys by remember { mutableStateOf(streamKeys) }
    LaunchedEffect(streamKeys, focusedStreamKey, listHasFocus, userMovedFromFirstResult) {
        val previous = previousStreamKeys
        previousStreamKeys = streamKeys
        val key = focusedStreamKey ?: return@LaunchedEffect
        val oldIndex = previous.indexOf(key)
        val newIndex = streamKeys.indexOf(key)
        if (oldIndex < 0 || newIndex < 0 || oldIndex == newIndex || !listHasFocus) return@LaunchedEffect
        val firstVisible = listState.firstVisibleItemIndex
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: firstVisible
        if (oldIndex > 0 && newIndex > 0) {
            val shift = newIndex - oldIndex
            val correctedFirst = (firstVisible + shift).coerceIn(0, (streamKeys.size - 1).coerceAtLeast(0))
            runCatching { listState.scrollToItem(correctedFirst, listState.firstVisibleItemScrollOffset) }
        } else if (newIndex < firstVisible || newIndex > lastVisible) {
            runCatching { listState.scrollToItem(newIndex) }
        }
        if (!filterRowHasFocus) {
            withFrameNanos { }
            runCatching { streamFocusRequesters[key]?.requestFocus() }
        }
    }

    // First results receive focus unless the user has already moved into the list or filters.
    LaunchedEffect(isLoading, firstStreamKey, userMovedFromFirstResult, firstResultFocusAssigned) {
        if (firstStreamKey != null &&
            (!waitForInitialFocusUntilLoaded || !isLoading) &&
            !userMovedFromFirstResult && !firstResultFocusAssigned
        ) {
            firstResultFocusAssigned = true
            firstStreamFocusRequestId += 1
        }
    }

    var trackedFirstStreamKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(firstStreamKey, selectedProvider, listHasFocus, focusedStreamKey) {
        val previousFirst = trackedFirstStreamKey
        val focusWasOnFirst = previousFirst != null && focusedStreamKey == previousFirst
        if (selectedProvider == null && firstStreamKey != null && previousFirst != null &&
            firstStreamKey != previousFirst && listHasFocus && focusWasOnFirst &&
            !userMovedFromFirstResult
        ) {
            firstStreamFocusRequestId += 1
        }
        trackedFirstStreamKey = firstStreamKey
    }

    LaunchedEffect(firstStreamFocusRequestId, firstStreamKey, userMovedFromFirstResult) {
        val requestedKey = firstStreamKey
        if (firstStreamFocusRequestId <= 0 || requestedKey == null || userMovedFromFirstResult) {
            return@LaunchedEffect
        }
        listState.scrollToItem(0)
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.index == 0 } }.first { it }
        withFrameNanos { }
        val requester = if (hasLeadingContent) leadingFocusRequester else null
        runCatching { (requester ?: streamFocusRequesters[requestedKey])?.requestFocus() }
    }

    LaunchedEffect(leadingFocusKey, restoreFocusedStream) {
        if (leadingFocusKey == null || leadingFocusRequester == null || restoreFocusedStream) {
            return@LaunchedEffect
        }
        listState.scrollToItem(0)
        repeat(30) {
            withFrameNanos { }
            val focused = runCatching { leadingFocusRequester.requestFocus() }.getOrDefault(false)
            if (focused) return@LaunchedEffect
        }
    }

    LaunchedEffect(restoreFocusedStream, restoreStreamIndex, streams.size) {
        if (!restoreFocusedStream) return@LaunchedEffect
        val targetIndex = com.nuvio.tv.ui.navigation.sourceSelectionRestoreTarget(restoreStreamIndex, streams.size)
        if (targetIndex == null) {
            onRestoreFocusHandled()
            return@LaunchedEffect
        }
        repeat(2) { withFrameNanos { } }
        try {
            listState.scrollToItem(targetIndex + if (hasLeadingContent) 1 else 0)
            withFrameNanos { }
            restoreFocusRequester.requestFocus()
        } catch (_: Exception) {
        }
        onRestoreFocusHandled()
    }

    val lastVisibleIndex by remember(listState) {
        androidx.compose.runtime.derivedStateOf {
            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
        }
    }
    LaunchedEffect(lastVisibleIndex, streams.size) {
        if (streams.isNotEmpty() && lastVisibleIndex >= streams.size - 20) onExpand()
    }

    Column(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (filterRowHeight != null) Modifier.height(filterRowHeight) else Modifier)
        ) {
            AnimatedVisibility(
                visible = showFilters && (availableProviders.isNotEmpty() || visibleSourceChips.isNotEmpty()),
                enter = fadeIn(animationSpec = tween(240)),
                exit = fadeOut(animationSpec = tween(180))
            ) {
                Box(modifier = Modifier.onFocusChanged { filterRowHasFocus = it.hasFocus }) {
                    AddonFilterChips(
                        addons = availableProviders,
                        sourceChips = visibleSourceChips,
                        selectedAddon = selectedProvider,
                        isStillFetching = isStillFetching,
                        onRefresh = {
                            userMovedFromFirstResult = false
                            firstResultFocusAssigned = false
                            onRefresh()
                        },
                        onAddonSelected = { provider ->
                            userMovedFromFirstResult = true
                            onProviderSelected(provider)
                        },
                        externalFocusRequesters = chipFocusRequesters,
                        externalOrderedNames = orderedProviders,
                        onUpKey = onFilterRowUp,
                        onFocusIndexChanged = { index ->
                            if (index != 1) userMovedFromFirstResult = true
                        },
                        chipListState = chipListState
                    )
                }
            }
        }

        if (resultsSpacing > 0.dp) {
            androidx.compose.foundation.layout.Spacer(Modifier.height(resultsSpacing))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = stateAlignment
        ) {
            when {
                error != null && !hasLeadingContent -> errorContent(error)
                streams.isEmpty() && isLoading && !hasLeadingContent -> loadingContent()
                streams.isEmpty() && !hasLeadingContent -> emptyContent()
                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = listModifier
                            .fillMaxSize()
                            .onFocusChanged {
                                listHasFocus = it.hasFocus
                                onListFocusChanged(it.hasFocus)
                            }
                            .onKeyEvent { event ->
                                if (event.nativeKeyEvent.action != KeyEvent.ACTION_DOWN) return@onKeyEvent false
                                if (event.nativeKeyEvent.repeatCount > 0) {
                                    val now = android.os.SystemClock.uptimeMillis()
                                    if (now - lastKeyRepeatDispatchRef.get() < 112L) return@onKeyEvent true
                                    lastKeyRepeatDispatchRef.set(now)
                                }
                                if (event.key == Key.DirectionDown) userMovedFromFirstResult = true
                                if (orderedProviders.isEmpty()) return@onKeyEvent false
                                val options = listOf<String?>(null) + orderedProviders
                                val currentIndex = options.indexOf(selectedProvider)
                                when (event.key) {
                                    Key.DirectionLeft -> if (isRtl) {
                                        if (currentIndex < options.lastIndex) selectProviderFromList(options[currentIndex + 1])
                                        true
                                    } else {
                                        if (currentIndex > 0) selectProviderFromList(options[currentIndex - 1])
                                        true
                                    }
                                    Key.DirectionRight -> if (isRtl) {
                                        if (currentIndex > 0) selectProviderFromList(options[currentIndex - 1])
                                        true
                                    } else {
                                        if (currentIndex < options.lastIndex) selectProviderFromList(options[currentIndex + 1])
                                        true
                                    }
                                    else -> false
                                }
                            },
                        verticalArrangement = listVerticalArrangement,
                        contentPadding = listContentPadding
                    ) {
                        leadingContent()
                        itemsIndexed(streams, key = { index, _ -> streamKeys[index] }) { index, stream ->
                            val key = streamKeys[index]
                            val requester = when {
                                restoreTargetIndex == index -> restoreFocusRequester
                                index == 0 && firstRowFocusRequester != null -> firstRowFocusRequester
                                else -> streamFocusRequesters.getValue(key)
                            }
                            val item = StreamSourceOverviewItem(
                                index = index,
                                key = key,
                                focusRequester = requester,
                                onFocusChanged = { focused ->
                                    if (focused) focusedStreamKey = key
                                    onRowFocusChanged(index, key, focused)
                                },
                                onUpKey = if (index == 0 && !hasLeadingContent && showFilters) {
                                    { focusController.requestFilter(selectedProvider) }
                                } else {
                                    null
                                }
                            )
                            rowContent(item, stream)
                        }
                        if (loadingFooter && isLoading) {
                            item(key = "loading-more") { loadingContent() }
                        }
                    }
                }
            }
        }
    }
}
