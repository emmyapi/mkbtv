@file:OptIn(
    androidx.tv.material3.ExperimentalTvMaterial3Api::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class
)

package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.nuvio.tv.core.player.displayedHouseholdSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.focusRequester
import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.SourceChipStatus
import com.nuvio.tv.ui.theme.NuvioTheme
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.ui.util.localizeEpisodeTitle
import androidx.compose.ui.platform.LocalContext

@Composable
internal fun StreamSourcesSidePanel(
    uiState: PlayerUiState,
    currentFilename: String?,
    streamsFocusRequester: FocusRequester,
    onClose: () -> Unit,
    onReload: () -> Unit,
    onAddonFilterSelected: (String?) -> Unit,
    onStreamSelected: (Stream) -> Unit,
    onExpandStreams: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val overviewFocusController = remember { com.nuvio.tv.ui.screens.stream.StreamSourceOverviewFocusController() }
    val closeButtonFocusRequester = remember { FocusRequester() }
    val context = LocalContext.current
    val seasonEpisodeCode = if (uiState.currentSeason != null && uiState.currentEpisode != null) {
        stringResource(
            R.string.season_episode_format,
            uiState.currentSeason,
            uiState.currentEpisode
        )
    } else {
        null
    }
    val localizedEpisodeTitle = uiState.currentEpisodeTitle
        ?.takeIf { it.isNotBlank() }
        ?.localizeEpisodeTitle(context)
    val contentInfoText = when {
        seasonEpisodeCode != null && localizedEpisodeTitle != null -> "$seasonEpisodeCode • $localizedEpisodeTitle"
        seasonEpisodeCode != null -> seasonEpisodeCode
        else -> uiState.title
    }

    LaunchedEffect(uiState.sourceFilteredStreams.isNotEmpty()) {
        if (uiState.sourceFilteredStreams.isNotEmpty()) return@LaunchedEffect
        withFrameNanos { }
        val hasFilters = uiState.sourceAvailableAddons.isNotEmpty() || uiState.sourceChips.isNotEmpty()
        if (hasFilters) overviewFocusController.requestSelectedFilter(markAsMoved = false)
        else runCatching { closeButtonFocusRequester.requestFocus() }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(520.dp)
            .clip(RoundedCornerShape(topStart = NuvioTheme.spacing.lg, bottomStart = NuvioTheme.spacing.lg))
            .background(NuvioTheme.colors.BackgroundElevated)
    ) {
        Column(modifier = Modifier.padding(NuvioTheme.spacing.xl)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.sources_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = NuvioTheme.colors.TextPrimary
                )

                DialogButton(
                    text = stringResource(R.string.sources_close),
                    onClick = onClose,
                    isPrimary = false,
                    modifier = Modifier
                        .focusRequester(closeButtonFocusRequester)
                        .onKeyEvent { event ->
                            if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN &&
                                event.key == Key.DirectionDown
                            ) {
                                overviewFocusController.requestSelectedFilter()
                                true
                            } else false
                        }
                )
            }

            Spacer(modifier = Modifier.height(NuvioTheme.spacing.lg))
            Text(
                text = contentInfoText,
                style = MaterialTheme.typography.bodyLarge,
                color = NuvioTheme.extendedColors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.lg))

            val playingSource = remember(uiState.sourceFilteredStreams, uiState.playingHouseholdSource) {
                uiState.sourceFilteredStreams.displayedHouseholdSource(uiState.playingHouseholdSource)
            }
            val currentStreamIndex = findCurrentStreamIndex(
                streams = uiState.sourceFilteredStreams,
                currentStreamInfoHash = uiState.currentStreamInfoHash,
                currentStreamFileIdx = uiState.currentStreamFileIdx,
                currentStreamAddonName = uiState.currentStreamAddonName,
                currentStreamUrl = uiState.currentStreamUrl,
                currentStreamName = uiState.currentStreamName,
                currentStreamDescription = uiState.currentStreamDescription,
                currentFilename = currentFilename
            )

            com.nuvio.tv.ui.screens.stream.StreamSourceOverview(
                streams = uiState.sourceFilteredStreams,
                availableProviders = uiState.sourceAvailableAddons,
                sourceChips = uiState.sourceChips,
                selectedProvider = uiState.sourceSelectedAddonFilter,
                isLoading = uiState.isLoadingSourceStreams,
                error = uiState.sourceStreamsError,
                showFilters = uiState.sourceChips.isNotEmpty() || uiState.sourceAvailableAddons.isNotEmpty(),
                isStillFetching = uiState.isLoadingSourceStreams ||
                    uiState.sourceChips.any { it.status == SourceChipStatus.LOADING },
                onRefresh = onReload,
                onProviderSelected = onAddonFilterSelected,
                onExpand = onExpandStreams,
                focusController = overviewFocusController,
                loadingContent = {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = NuvioTheme.spacing.xl),
                        contentAlignment = Alignment.Center
                    ) {
                        LoadingIndicator()
                    }
                },
                errorContent = { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White.copy(alpha = 0.85f)
                    )
                },
                emptyContent = {
                    Text(
                        text = stringResource(R.string.sources_no_streams),
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White.copy(alpha = 0.7f)
                    )
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                resultsSpacing = NuvioTheme.spacing.lg,
                listVerticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
                listContentPadding = PaddingValues(
                    start = NuvioTheme.spacing.sm,
                    top = 14.dp,
                    end = NuvioTheme.spacing.sm,
                    bottom = NuvioTheme.spacing.sm
                ),
                firstRowFocusRequester = streamsFocusRequester,
                loadingFooter = true,
                onFilterRowUp = {
                    try { closeButtonFocusRequester.requestFocus() } catch (_: Exception) {}
                },
                stateAlignment = Alignment.TopStart,
                rowContent = { item, stream ->
                    StreamItem(
                        stream = stream,
                        focusRequester = item.focusRequester,
                        isCurrentStream = item.index == currentStreamIndex && stream.behaviorHints?.nuvioFileId == null,
                        pendingSource = uiState.pendingHouseholdSource.takeIf { uiState.error == null },
                        playingSource = playingSource,
                        showFileSizeBadges = uiState.showFileSizeBadges,
                        showAddonLogo = uiState.showAddonLogo,
                        badgePlacement = uiState.streamBadgePlacement,
                        onClick = { onStreamSelected(stream) },
                        onFocusChanged = item.onFocusChanged,
                        onUpKey = item.onUpKey
                    )
                }
            )
        }
    }
}

internal fun findCurrentStreamIndex(
    streams: List<Stream>,
    currentStreamInfoHash: String?,
    currentStreamFileIdx: Int?,
    currentStreamAddonName: String?,
    currentStreamUrl: String?,
    currentStreamName: String?,
    currentStreamDescription: String?,
    currentFilename: String?
): Int {
    if (streams.isEmpty()) return -1

    // Strategy 1: match by infoHash + fileIdx + addonName (most precise for debrid streams)
    if (!currentStreamInfoHash.isNullOrBlank()) {
        val hashMatch = streams.indexOfFirst { stream ->
            val streamInfoHash = stream.infoHash ?: stream.clientResolve?.infoHash
            val streamFileIdx = stream.fileIdx ?: stream.clientResolve?.fileIdx
            streamInfoHash.equals(currentStreamInfoHash, ignoreCase = true) &&
                (currentStreamFileIdx == null || streamFileIdx == currentStreamFileIdx) &&
                (currentStreamAddonName == null || stream.addonName == currentStreamAddonName)
        }
        if (hashMatch >= 0) return hashMatch
    }

    // Strategy 2: match by addon + URL (works for non-debrid HTTP streams)
    if (!currentStreamUrl.isNullOrBlank() && !currentStreamAddonName.isNullOrBlank()) {
        val urlMatch = streams.indexOfFirst { stream ->
            stream.addonName == currentStreamAddonName &&
                stream.getStreamUrl() == currentStreamUrl
        }
        if (urlMatch >= 0) return urlMatch
    }

    // Fallback: match by URL only (without addon filter)
    if (!currentStreamUrl.isNullOrBlank()) {
        val urlMatch = streams.indexOfFirst { stream ->
            stream.getStreamUrl() == currentStreamUrl
        }
        if (urlMatch >= 0) return urlMatch
    }

    // Addons may issue a new URL per request, so match what identifies the release instead.
    // Filenames and templates can repeat across streams, so only trust a single result.
    if (!currentFilename.isNullOrBlank()) {
        val filenameMatches = streams.indices.filter { index ->
            val stream = streams[index]
            (stream.behaviorHints?.filename ?: stream.clientResolve?.filename) == currentFilename &&
                (currentStreamAddonName == null || stream.addonName == currentStreamAddonName)
        }
        filenameMatches.singleOrNull()?.let { return it }
    }

    if (!currentStreamName.isNullOrBlank()) {
        val nameMatches = streams.indices.filter { index ->
            val stream = streams[index]
            (stream.name ?: stream.addonName) == currentStreamName &&
                (currentStreamAddonName == null || stream.addonName == currentStreamAddonName) &&
                (currentStreamDescription == null || stream.description == currentStreamDescription)
        }
        nameMatches.singleOrNull()?.let { return it }
    }

    return -1
}
