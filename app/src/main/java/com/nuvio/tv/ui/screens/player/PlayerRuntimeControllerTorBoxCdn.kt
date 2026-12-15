package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.torbox.TORBOX_CDN_AUTO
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

/** A rebuffer that lasts this long counts as a stall of the delivery network. */
internal const val TORBOX_LONG_STALL_MS = 5_000L
/** Two long stalls inside this window switch the account to another CDN. */
internal const val TORBOX_STALL_WINDOW_MS = 10L * 60L * 1000L
/** At most one automatic switch in this period, so two bad networks cannot flap. */
internal const val TORBOX_AUTO_SWITCH_INTERVAL_MS = 30L * 60L * 1000L
/** Buffering that starts this soon after a seek belongs to the seek. */
internal const val TORBOX_SEEK_GRACE_MS = 3_000L

/**
 * TorBox's recommended network first; BunnyCDN when that one stalls, and back. Any other region
 * was chosen on purpose (for example after the speed test) and is left alone. Cloudflare is
 * TorBox's fallback.
 */
internal fun nextTorBoxCdnAfterStalls(current: String?): String? = when (current) {
    TORBOX_CDN_AUTO -> TORBOX_CDN_BUNNY
    TORBOX_CDN_BUNNY -> TORBOX_CDN_AUTO
    else -> null
}

private const val TORBOX_CDN_BUNNY = "hare"

/** A rebuffer that starts inside the seek grace period is the seek loading, not a stall. */
internal fun isSeekRebuffer(rebufferStartedAtMs: Long, lastSeekAtMs: Long): Boolean =
    lastSeekAtMs != 0L && rebufferStartedAtMs - lastSeekAtMs in 0L..TORBOX_SEEK_GRACE_MS

/** Records [nowMs] and reports whether the stalls inside the window now call for a switch. */
internal fun ArrayDeque<Long>.recordLongStall(nowMs: Long, lastSwitchAtMs: Long): Boolean {
    while (isNotEmpty() && nowMs - first() > TORBOX_STALL_WINDOW_MS) removeFirst()
    addLast(nowMs)
    val switchedRecently = lastSwitchAtMs != 0L && nowMs - lastSwitchAtMs < TORBOX_AUTO_SWITCH_INTERVAL_MS
    return size >= 2 && !switchedRecently
}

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
    // The user's own test takes over from an automatic switch in progress.
    torBoxAutoCdnJob?.cancel()
    torBoxLongStallJob?.cancel()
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

/**
 * Called when a rebuffer starts. If it is still buffering after [TORBOX_LONG_STALL_MS] it counts
 * as a long stall; the second inside [TORBOX_STALL_WINDOW_MS] moves the TorBox account between
 * Auto and BunnyCDN and reopens the stream at the playhead. Seeks do not count.
 */
internal fun PlayerRuntimeController.watchTorBoxStall(rebufferStartedAt: Long) {
    if (!_uiState.value.canTestTorBoxCdn() || torBoxCdnJob?.isActive == true || torBoxAutoCdnJob?.isActive == true) return
    if (isSeekRebuffer(rebufferStartedAt, lastSeekAtMs)) return
    val streamUrl = currentStreamUrl
    if (torBoxLongStallStreamUrl != streamUrl) {
        torBoxLongStallTimesMs.clear()
        torBoxLongStallStreamUrl = streamUrl
    }
    torBoxLongStallJob?.cancel()
    torBoxLongStallJob = scope.launch {
        delay(TORBOX_LONG_STALL_MS)
        if (rebufferStartedAtMs != rebufferStartedAt || currentStreamUrl != streamUrl) return@launch
        val now = android.os.SystemClock.elapsedRealtime()
        if (!torBoxLongStallTimesMs.recordLongStall(now, torBoxAutoCdnSwitchedAtMs)) return@launch
        val guard = _uiState.value.torBoxGuardBase?.toHttpUrlOrNull() ?: return@launch
        if (isPartyControlLocked || torBoxCdnJob?.isActive == true) return@launch
        torBoxAutoCdnSwitchedAtMs = now
        torBoxLongStallTimesMs.clear()
        torBoxAutoCdnJob = scope.launch {
            val next = try {
                val current = torBoxCdnClient.state(guard).selection
                val next = nextTorBoxCdnAfterStalls(current)
                if (next == null) {
                    Log.i(PlayerRuntimeController.TAG, "TORBOX_AUTO_CDN: repeated stalls; keeping the chosen region $current")
                    return@launch
                }
                torBoxCdnClient.select(guard, next)
                next
            } catch (e: IOException) {
                Log.w(PlayerRuntimeController.TAG, "TORBOX_AUTO_CDN: switch failed: ${e.message}")
                return@launch
            }
            if (currentStreamUrl != streamUrl) return@launch
            Log.i(PlayerRuntimeController.TAG, "TORBOX_AUTO_CDN: repeated stalls, switched account CDN to $next")
            showTorBoxCdnStatus(context.getString(
                R.string.torbox_cdn_player_auto_switched,
                if (next == TORBOX_CDN_AUTO) context.getString(R.string.torbox_cdn_auto) else context.torBoxCdnRegionLabel(next)
            ))
            hideTorBoxCdnStatusJob = scope.launch {
                delay(TORBOX_CDN_STATUS_MS)
                _uiState.update { it.copy(torBoxCdnStatus = null) }
            }
            scheduleDeferredPlayerReinitialize(fromPositionMs = currentPlaybackPositionMs()?.coerceAtLeast(0L) ?: 0L)
        }
    }
}
