package com.nuvio.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * DefaultLoadControl with a byte target tied to the device memory budget, and a back
 * buffer / budget that can be adjusted at runtime once we know whether the stream is
 * really DV7.
 *
 * On a DV-capable display AUTO arms conversion for every file, but most never actually
 * convert. So we build with the full budget and the user's back buffer, then tighten
 * only for confirmed DV7 via the override setters below.
 */
@UnstableApi
class BitrateAwareLoadControl(
    minBufferMs: Int,
    maxBufferMs: Int,
    bufferForPlaybackMs: Int,
    bufferForPlaybackAfterRebufferMs: Int,
    prioritizeTimeOverSizeThresholds: Boolean,
    backBufferDurationMs: Int,
    retainBackBufferFromKeyframe: Boolean,
    /** Memory ceiling in bytes. */
    private val budgetBytes: Long,
    allocator: DefaultAllocator = DefaultAllocator(/* trimOnReset= */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE, 64)
) : DefaultLoadControl(
    allocator,
    minBufferMs,
    maxBufferMs,
    bufferForPlaybackMs,
    bufferForPlaybackAfterRebufferMs,
    /* targetBufferBytes= */ C.LENGTH_UNSET,
    prioritizeTimeOverSizeThresholds,
    backBufferDurationMs,
    retainBackBufferFromKeyframe
) {

    // Effective back buffer (µs) when >= 0, else the constructed value. The player polls
    // getBackBufferDurationUs, so this can change mid-playback.
    @Volatile
    private var backBufferOverrideUs: Long = -1L

    /** Set the back buffer at runtime; negative restores the constructed value. */
    fun setBackBufferDurationOverrideMs(ms: Int) {
        backBufferOverrideUs = if (ms < 0) -1L else ms.toLong() * 1000L
    }

    // Effective byte budget when >= 0, else the constructed budget. Re-read on track
    // (re)selection, so this can change mid-playback.
    @Volatile
    private var budgetBytesOverride: Long = -1L

    /** Set the byte budget at runtime; negative restores the constructed budget. */
    fun setBudgetBytesOverride(bytes: Long) {
        budgetBytesOverride = if (bytes < 0L) -1L else bytes
    }

    private val effectiveBudgetBytes: Long
        get() = if (budgetBytesOverride >= 0L) budgetBytesOverride else budgetBytes

    // Playback must always be able to start and resume, however large the stream is.
    private val overBudgetFloorUs =
        maxOf(OVER_BUDGET_FLOOR_MS, bufferForPlaybackMs, bufferForPlaybackAfterRebufferMs) * 1000L

    /**
     * Prioritizing time over size makes the default control ignore the byte budget until the
     * minimum buffer duration is loaded. With a 60 s minimum a 60 Mbit/s film then takes 450 MB,
     * more than the whole heap of a 2 GB TV. Only the first seconds may exceed the budget; past
     * them loading pauses at the budget and continues as soon as playback frees memory.
     */
    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!super.shouldContinueLoading(parameters)) return false
        val floorUs = Util.getMediaDurationForPlayoutDuration(overBudgetFloorUs, parameters.playbackSpeed)
        return parameters.bufferedDurationUs < floorUs ||
            allocator.totalBytesAllocated < effectiveBudgetBytes
    }

    override fun getBackBufferDurationUs(playerId: PlayerId): Long {
        val override = backBufferOverrideUs
        return if (override >= 0L) override else super.getBackBufferDurationUs(playerId)
    }

    override fun calculateTargetBufferBytes(
        trackSelectionArray: Array<out ExoTrackSelection?>
    ): Int {
        // Target = the memory budget. Time (Max Buffer Duration) is the real limit; this is
        // just the memory cap. Sizing from advertised bitrate starved variable-bitrate peaks,
        // so let high-bitrate fill up to the budget and low-bitrate stop at the time limit.
        return effectiveBudgetBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private companion object {
        const val OVER_BUDGET_FLOOR_MS = 15_000
    }
}
