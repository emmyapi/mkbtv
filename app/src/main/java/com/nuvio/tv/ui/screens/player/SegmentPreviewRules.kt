package com.nuvio.tv.ui.screens.player

import kotlin.math.abs

internal const val SEGMENT_PREVIEW_CONTEXT_MS = 3_000L
internal const val SEGMENT_PREVIEW_SEEK_TOLERANCE_MS = 1_000L
internal const val SEGMENT_PREVIEW_SEEK_TIMEOUT_MS = 8_000L

internal enum class SegmentPreviewPhase {
    SEEKING_TO_PREROLL,
    BEFORE_SEGMENT,
    AFTER_SEGMENT
}

internal enum class SegmentPreviewAction {
    WAIT,
    START_PLAYING,
    SKIP_SEGMENT,
    FINISH
}

internal data class SegmentPreviewPlan(
    val startMs: Long,
    val endMs: Long,
    val durationMs: Long,
    val preRollStartMs: Long,
    val postRollEndMs: Long
) {
    fun action(phase: SegmentPreviewPhase, positionMs: Long): SegmentPreviewAction = when (phase) {
        SegmentPreviewPhase.SEEKING_TO_PREROLL ->
            if (abs(positionMs - preRollStartMs) <= SEGMENT_PREVIEW_SEEK_TOLERANCE_MS)
                SegmentPreviewAction.START_PLAYING else SegmentPreviewAction.WAIT
        SegmentPreviewPhase.BEFORE_SEGMENT ->
            // A segment that runs to the end of the file has no tail to play; seeking there would
            // end playback, so the test stops at the segment start instead.
            if (positionMs < startMs) SegmentPreviewAction.WAIT
            else if (endMs >= durationMs) SegmentPreviewAction.FINISH
            else SegmentPreviewAction.SKIP_SEGMENT
        SegmentPreviewPhase.AFTER_SEGMENT ->
            // Players can end a file slightly before its reported duration, so a tail clipped at the
            // file end finishes one tolerance early instead of waiting for a position never reached.
            if (positionMs >= minOf(postRollEndMs, durationMs - SEGMENT_PREVIEW_SEEK_TOLERANCE_MS))
                SegmentPreviewAction.FINISH else SegmentPreviewAction.WAIT
    }

    companion object {
        fun create(startMs: Long, endMs: Long, durationMs: Long): SegmentPreviewPlan? {
            if (durationMs <= 0L || startMs !in 0 until endMs || endMs > durationMs) return null
            val preRollStart = if (startMs > 0L) (startMs - SEGMENT_PREVIEW_CONTEXT_MS).coerceAtLeast(0L) else 0L
            val postRollEnd = if (endMs < durationMs) (endMs + SEGMENT_PREVIEW_CONTEXT_MS).coerceAtMost(durationMs) else durationMs
            return SegmentPreviewPlan(startMs, endMs, durationMs, preRollStart, postRollEnd)
        }
    }
}

internal data class SegmentPreviewSession(
    val plan: SegmentPreviewPlan,
    val phase: SegmentPreviewPhase,
    val startedAtElapsedMs: Long
)
