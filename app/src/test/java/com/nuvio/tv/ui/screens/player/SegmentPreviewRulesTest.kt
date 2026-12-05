package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SegmentPreviewRulesTest {
    @Test
    fun `preview surrounds a middle segment by three seconds and skips its full interval`() {
        val plan = SegmentPreviewPlan.create(startMs = 20_000, endMs = 35_000, durationMs = 90_000)!!

        assertEquals(17_000, plan.preRollStartMs)
        assertEquals(38_000, plan.postRollEndMs)
        assertEquals(SegmentPreviewAction.WAIT, plan.action(SegmentPreviewPhase.SEEKING_TO_PREROLL, 15_000))
        assertEquals(SegmentPreviewAction.START_PLAYING, plan.action(SegmentPreviewPhase.SEEKING_TO_PREROLL, 17_000))
        assertEquals(SegmentPreviewAction.WAIT, plan.action(SegmentPreviewPhase.BEFORE_SEGMENT, 19_999))
        assertEquals(SegmentPreviewAction.SKIP_SEGMENT, plan.action(SegmentPreviewPhase.BEFORE_SEGMENT, 20_000))
        assertEquals(SegmentPreviewAction.WAIT, plan.action(SegmentPreviewPhase.AFTER_SEGMENT, 37_999))
        assertEquals(SegmentPreviewAction.FINISH, plan.action(SegmentPreviewPhase.AFTER_SEGMENT, 38_000))
    }

    @Test
    fun `preview does not seek before zero or after the file end`() {
        val beginsAtZero = SegmentPreviewPlan.create(startMs = 0, endMs = 8_000, durationMs = 90_000)!!
        val endsAtDuration = SegmentPreviewPlan.create(startMs = 80_000, endMs = 90_000, durationMs = 90_000)!!

        assertEquals(0, beginsAtZero.preRollStartMs)
        assertEquals(11_000, beginsAtZero.postRollEndMs)
        assertEquals(77_000, endsAtDuration.preRollStartMs)
        assertEquals(90_000, endsAtDuration.postRollEndMs)
    }

    @Test
    fun `preview context is clipped when a boundary is close to file edge`() {
        val plan = SegmentPreviewPlan.create(startMs = 1_000, endMs = 89_000, durationMs = 90_000)!!

        assertEquals(0, plan.preRollStartMs)
        assertEquals(90_000, plan.postRollEndMs)
    }

    @Test
    fun `preview of a segment ending at the file end stops instead of seeking past the end`() {
        val plan = SegmentPreviewPlan.create(startMs = 80_000, endMs = 90_000, durationMs = 90_000)!!

        assertEquals(SegmentPreviewAction.WAIT, plan.action(SegmentPreviewPhase.BEFORE_SEGMENT, 79_999))
        assertEquals(SegmentPreviewAction.FINISH, plan.action(SegmentPreviewPhase.BEFORE_SEGMENT, 80_000))
    }

    @Test
    fun `tail clipped at the file end finishes before the reported duration`() {
        val plan = SegmentPreviewPlan.create(startMs = 1_000, endMs = 89_000, durationMs = 90_000)!!

        assertEquals(SegmentPreviewAction.WAIT, plan.action(SegmentPreviewPhase.AFTER_SEGMENT, 88_999))
        assertEquals(SegmentPreviewAction.FINISH, plan.action(SegmentPreviewPhase.AFTER_SEGMENT, 89_000))
    }

    @Test
    fun `preview rejects reversed and out of range boundaries`() {
        assertNull(SegmentPreviewPlan.create(startMs = 35_000, endMs = 20_000, durationMs = 90_000))
        assertNull(SegmentPreviewPlan.create(startMs = 0, endMs = 90_001, durationMs = 90_000))
        assertNull(SegmentPreviewPlan.create(startMs = 0, endMs = 0, durationMs = 90_000))
    }
}
