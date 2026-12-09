package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.torbox.TorBoxCdnMeasurement
import com.nuvio.tv.core.torbox.fastestRegion
import com.nuvio.tv.core.torbox.torBoxHomeBase
import com.nuvio.tv.ui.screens.settings.torBoxCdnRegionLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.Locale

private const val TORBOX_CDN_STATUS_MS = 5_000L

internal fun PlayerRuntimeController.bindTorBoxCdn() {
    scope.launch {
        addonRepository.getInstalledAddons()
            .map { it.torBoxHomeBase()?.toString() }
            .distinctUntilChanged()
            .collect { base -> _uiState.update { it.copy(torBoxGuardBase = base) } }
    }
}

/** The current stream plays through TorBox Home, so reloading it fetches a link on the account's current CDN. */
internal fun PlayerUiState.canTestTorBoxCdn(): Boolean {
    val base = torBoxGuardBase ?: return false
    return currentStreamUrl?.startsWith("$base/play/") == true
}

/**
 * Stops the stream, measures the nearby TorBox CDNs, switches the account to the fastest and
 * reloads the stream at the same position, so the switch applies to the video that is playing.
 * Pressing the button again during the test stops it and resumes without a change.
 */
internal fun PlayerRuntimeController.testTorBoxCdn() {
    if (torBoxCdnJob?.isActive == true) {
        torBoxCdnStoppedByUser = true
        torBoxCdnJob?.cancel()
        return
    }
    val state = _uiState.value
    if (!state.canTestTorBoxCdn() || isPartyControlLocked) return
    val guard = state.torBoxGuardBase?.toHttpUrlOrNull() ?: return
    val streamUrl = currentStreamUrl
    val position = currentPlaybackPositionMs()?.coerceAtLeast(0L) ?: 0L
    val resumePaused = userPausedManually

    rememberCurrentTrackPreferenceForEngineSwitch()
    if (position > 0L) {
        pendingResumeProgress = null
        _uiState.update { it.copy(pendingSeekPosition = position) }
    }
    torBoxCdnStoppedByUser = false
    showTorBoxCdnStatus(context.getString(R.string.torbox_cdn_player_starting))
    _uiState.update {
        it.copy(
            torBoxCdnTesting = true,
            showControls = false,
            showMoreDialog = false,
            showPauseOverlay = false,
            showLoadingOverlay = it.loadingOverlayEnabled
        )
    }
    // Playback would compete with the test for bandwidth, so the stream stops until the test ends.
    releasePlayer(flushPlaybackState = true, keepTorrentStream = true)

    torBoxCdnJob = scope.launch {
        var outcome: String? = null
        try {
            outcome = measureAndSelectTorBoxCdn(guard)
        } finally {
            if (torBoxCdnStoppedByUser) outcome = context.getString(R.string.torbox_cdn_player_stopped)
            _uiState.update { it.copy(torBoxCdnTesting = false) }
            // Leaving the player cancels the scope; only a stopped or finished test reloads.
            if (scope.isActive && currentStreamUrl == streamUrl) {
                outcome?.let(::showTorBoxCdnStatus)
                hideTorBoxCdnStatusJob = scope.launch {
                    delay(TORBOX_CDN_STATUS_MS)
                    _uiState.update { it.copy(torBoxCdnStatus = null) }
                }
                reinitializeCurrentStream(startPaused = resumePaused)
            }
        }
    }
}

private suspend fun PlayerRuntimeController.measureAndSelectTorBoxCdn(guard: HttpUrl): String {
    val servers = try {
        torBoxCdnClient.servers()
    } catch (e: IOException) {
        Log.w(PlayerRuntimeController.TAG, "TorBox CDN list failed: ${e.message}")
        return context.getString(R.string.torbox_cdn_list_failed)
    }
    val results = LinkedHashMap<String, TorBoxCdnMeasurement>()
    servers.forEachIndexed { index, server ->
        showTorBoxCdnStatus(
            context.getString(
                R.string.torbox_cdn_player_testing,
                context.torBoxCdnRegionLabel(server.region),
                index + 1,
                servers.size
            )
        )
        results[server.region] = torBoxCdnClient.measure(server)
    }
    val fastest = results.fastestRegion() ?: return context.getString(R.string.torbox_cdn_player_no_answer)
    val label = context.torBoxCdnRegionLabel(fastest)
    val speed = String.format(Locale.getDefault(), "%.0f", (results.getValue(fastest) as TorBoxCdnMeasurement.Measured).mbitPerSecond)
    return try {
        if (torBoxCdnClient.state(guard).selection == fastest) {
            context.getString(R.string.torbox_cdn_player_kept, label, speed)
        } else {
            showTorBoxCdnStatus(context.getString(R.string.torbox_cdn_applying))
            torBoxCdnClient.select(guard, fastest)
            context.getString(R.string.torbox_cdn_player_switched, label, speed)
        }
    } catch (e: IOException) {
        context.getString(R.string.torbox_cdn_apply_failed, e.message?.ifBlank { null } ?: e.javaClass.simpleName)
    }
}

private fun PlayerRuntimeController.showTorBoxCdnStatus(text: String) {
    hideTorBoxCdnStatusJob?.cancel()
    _uiState.update { it.copy(torBoxCdnStatus = text) }
}
