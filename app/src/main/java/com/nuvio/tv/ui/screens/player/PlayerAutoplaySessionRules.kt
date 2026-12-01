package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.AddonStreams
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onStart

internal fun shouldResetEpisodePickerRows(
    requestChanged: Boolean,
    forceRefresh: Boolean,
    freshGroups: List<AddonStreams>?
): Boolean = requestChanged || forceRefresh || freshGroups != null

/** Present the latest usable offers immediately while the same source search finishes. */
internal fun Flow<NetworkResult<List<AddonStreams>>>.withEpisodePickerResults(
    freshGroups: List<AddonStreams>?
): Flow<NetworkResult<List<AddonStreams>>> {
    if (freshGroups == null) return this
    return filter { it is NetworkResult.Success && it.data.any { group -> group.streams.isNotEmpty() } }
        .onStart { emit(NetworkResult.Success(freshGroups)) }
}

/** Manual continuation uses the active group unless the user enabled fallback to a ranked source. */
internal fun PlayerSettings.forNextEpisodeAutoPlay(): PlayerSettings? {
    if (streamAutoPlayMode != StreamAutoPlayMode.MANUAL) return this
    if (!streamAutoPlayNextEpisodeEnabled && !streamAutoPlayPreferBingeGroupForNextEpisode) return null
    val groupOnly = streamAutoPlayPreferBingeGroupForNextEpisode &&
        (!streamAutoPlayNextEpisodeEnabled || !streamAutoPlayNextEpisodeFallbackEnabled)
    return copy(
        streamAutoPlayMode = if (groupOnly) StreamAutoPlayMode.MANUAL else StreamAutoPlayMode.FIRST_STREAM,
        streamAutoPlaySource = StreamAutoPlaySource.ALL_SOURCES,
        streamAutoPlaySelectedAddons = emptySet(),
        streamAutoPlaySelectedPlugins = emptySet(),
        streamAutoPlayRegex = ""
    )
}

internal fun nextConsecutiveAutoPlayCount(
    currentCount: Int,
    isAutoPlay: Boolean,
): Int = if (isAutoPlay) currentCount + 1 else 0
