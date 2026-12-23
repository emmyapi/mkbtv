package com.nuvio.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BitrateAwareLoadControlTest {
    private val playerId = mockk<PlayerId>(relaxed = true)
    private val timeline = mockk<Timeline>(relaxed = true)
    private val period = MediaSource.MediaPeriodId(Any())
    private val allocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
    private val budgetSegments = 16
    private val control = BitrateAwareLoadControl(
        minBufferMs = 60_000,
        maxBufferMs = 120_000,
        bufferForPlaybackMs = 5_000,
        bufferForPlaybackAfterRebufferMs = 10_000,
        prioritizeTimeOverSizeThresholds = true,
        backBufferDurationMs = 0,
        retainBackBufferFromKeyframe = true,
        budgetBytes = budgetSegments.toLong() * C.DEFAULT_BUFFER_SEGMENT_SIZE,
        allocator = allocator,
    )

    private fun loadsAt(bufferedSeconds: Int) = control.shouldContinueLoading(
        LoadControl.Parameters(
            playerId, timeline, period, 0L, bufferedSeconds * 1_000_000L, 1f, true, false, C.TIME_UNSET, C.TIME_UNSET
        )
    )

    @Test
    fun `the byte budget holds before the minimum duration is buffered`() {
        control.onPrepared(playerId)
        val segments = List(budgetSegments) { allocator.allocate() }

        // Enough to start and resume is always loaded, even over the budget.
        assertTrue(loadsAt(10))
        assertFalse(loadsAt(20))

        // Playback frees memory, and the buffer is topped up without draining first.
        allocator.release(segments.first())
        assertTrue(loadsAt(20))
    }
}
