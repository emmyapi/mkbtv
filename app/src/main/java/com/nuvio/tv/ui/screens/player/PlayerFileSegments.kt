package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import androidx.media3.exoplayer.SeekParameters
import com.nuvio.tv.data.repository.SegmentKind
import com.nuvio.tv.data.repository.SegmentMedia
import com.nuvio.tv.data.repository.SegmentStatus
import com.nuvio.tv.data.repository.EditionSegments
import com.nuvio.tv.data.repository.SkipInterval
import com.nuvio.tv.data.repository.segmentCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class SegmentFile(val url: String, val video: String?, val season: Int?, val episode: Int?, val duration: Long)

// Lives exclusively in the controller's unsaved StateFlow. Its lifetime ends with this file.
data class SegmentDraft(
    val startMs: Long,
    val endMs: Long? = null,
    val durationMs: Long,
    val kind: SegmentKind = SegmentKind.INTRO,
    val sending: Boolean = false,
    val status: SegmentStatus? = null,
    val localSaved: Boolean = false
) {
    val received: Boolean get() = status == SegmentStatus.SENT || status == SegmentStatus.LOCAL_UPDATED
}

internal fun PlayerRuntimeController.invalidateFileSegments() {
    segmentFileGeneration++
    segmentLookupJob?.cancel()
    segmentSubmitJob?.cancel()
    segmentPreviewJob?.cancel()
    segmentPreviewJob = null
    segmentPreviewSession = null
    segmentFile = null
    segmentTarget = null
    segmentResumeAfterDialog = false
    localSegmentOverrides = emptyList()
    localSegmentOverrideUpdates.clear()
    theIntroDbSegments = EditionSegments()
    skipIntervals = emptyList()
    autoSkippedIntervalKeys.clear()
    _uiState.update { it.copy(canMarkSegment = false, segmentDraft = null,
        segmentPreviewActive = false,
        activeSkipInterval = null, activeSkipTargetsPostCredits = false, skipIntervalDismissed = false) }
}

private fun PlayerRuntimeController.currentSegmentFile(): SegmentFile? {
    if (!hasRenderedFirstFrame || _playbackTimeline.value.isLive || currentStreamUrl.isBlank()) return null
    val duration = currentPlaybackDurationMs().takeIf { it > 0 } ?: return null
    return SegmentFile(currentStreamUrl, currentVideoId, currentSeason, currentEpisode, duration)
}

internal fun PlayerRuntimeController.refreshFileSegments() {
    if (isPartyControlLocked && _uiState.value.segmentDraft != null) closeSegmentEditor()
    val file = currentSegmentFile() ?: return
    if (file == segmentFile) return
    val previous = segmentFile
    if (previous != null && previous.copy(duration = file.duration) != file) clearChapterSkipState()
    else invalidateFileSegments()
    segmentFile = file
    val generation = segmentFileGeneration
    val content = contentId ?: return
    val effective = file.video ?: content
    val movie = contentType.equals("movie", true)
    val anime = effective.startsWith("kitsu:") || effective.startsWith("mal:")
    val metaImdb = contentType?.let { metaRepository.getCachedMeta(it, content)?.imdbId }
    val direct = if (anime && !movie) null else
        SegmentMedia.resolve(movie, file.season, file.episode, content, effective, metaImdb)
    fun current() = generation == segmentFileGeneration && file == currentSegmentFile()
    fun acceptTarget(target: SegmentMedia?) {
        segmentTarget = target
        _uiState.update { it.copy(canMarkSegment = target != null && file.duration in 300_000..21_600_000) }
    }
    acceptTarget(direct)
    segmentLookupJob = scope.launch {
        try {
            val ep = if (anime) effective.split(':').getOrNull(2)?.toIntOrNull() ?: file.episode else file.episode
            val target = direct ?: if (anime && !movie && ep != null) withTimeoutOrNull(8_000L) {
                skipIntroRepository.resolveAnimeTarget(effective, ep)
            } else null
            if (!current()) return@launch
            acceptTarget(target)
            if (!skipIntroEnabled) return@launch
            val fetchedOverrides = target?.let {
                skipIntroRepository.localSegments(profileId, it, file.duration)
            }.orEmpty()
            if (!current()) return@launch
            localSegmentOverrides = com.nuvio.tv.data.repository.mergeSegmentSources(
                localSegmentOverrideUpdates.values.toList(), fetchedOverrides
            )
            updateEditionSkipIntervals()
            val marks = target?.let { skipIntroRepository.primarySegments(it, file.duration) } ?: EditionSegments()
            if (!current()) return@launch
            theIntroDbSegments = marks
            updateEditionSkipIntervals()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep any already received intervals; provider failures must never interrupt playback.
        }
    }
}

internal fun PlayerRuntimeController.updateEditionSkipIntervals() {
    val file = segmentFile ?: return
    if (skipIntroEnabled) {
        val external = theIntroDbSegments.forPlayback(file.duration, skipDetectionChapters.map { it.startMs })
        skipIntervals = com.nuvio.tv.data.repository.mergeSegmentSources(localSegmentOverrides, external)
    }
}

internal fun PlayerRuntimeController.markSegment() {
    val file = segmentFile ?: return
    if (file != currentSegmentFile() || segmentTarget == null || !_uiState.value.canMarkSegment ||
        isPartyControlLocked) return
    val position = currentPlaybackPositionMs()?.takeIf { it in 0..file.duration } ?: return
    val draft = _uiState.value.segmentDraft
    if (draft == null) {
        resetPostPlayOverlayState()
        _uiState.update { it.copy(segmentDraft = SegmentDraft(position, durationMs = file.duration),
            activeSkipInterval = null, showControls = true) }
    } else if (draft.endMs == null) {
        segmentResumeAfterDialog = hasActivePlayIntent()
        _uiState.update { it.copy(segmentDraft = draft.copy(endMs = position), showControls = true) }
        hideControlsJob?.cancel()
        setPlaybackPaused(true)
        publishPartyPlayback(paused = true)
    }
}

internal fun PlayerRuntimeController.closeSegmentEditor() {
    val draft = _uiState.value.segmentDraft ?: return
    if (segmentPreviewSession != null) cancelSegmentPreview()
    segmentSubmitJob?.cancel()
    _uiState.update { it.copy(segmentDraft = null, showControls = true) }
    if (draft.endMs != null && segmentResumeAfterDialog && !isPartyControlLocked && segmentFile == currentSegmentFile()) {
        setPlaybackPaused(false)
        publishPartyPlayback(paused = false)
    }
    segmentResumeAfterDialog = false
    scheduleHideControls()
}

internal fun PlayerRuntimeController.editSegment(kind: SegmentKind, start: Long, end: Long) {
    val draft = _uiState.value.segmentDraft ?: return
    if (draft.sending || draft.received || draft.endMs == null) return
    val nextStart = start.coerceIn(0, draft.durationMs)
    val nextEnd = end.coerceIn(0, draft.durationMs)
    val changed = kind != draft.kind || nextStart != draft.startMs || nextEnd != draft.endMs
    _uiState.update { it.copy(segmentDraft = draft.copy(kind = kind, startMs = start.coerceIn(0, draft.durationMs),
        endMs = nextEnd, status = draft.status?.takeIf { value -> value == SegmentStatus.UNCERTAIN },
        localSaved = if (changed) false else draft.localSaved)) }
}

/** Seek the paused video behind the editor to the boundary being adjusted. */
internal fun PlayerRuntimeController.previewSegmentBoundary(positionMs: Long) {
    val draft = _uiState.value.segmentDraft ?: return
    val file = segmentFile ?: return
    if (draft.endMs == null || draft.sending || draft.received || segmentPreviewSession != null ||
        file != currentSegmentFile() || isPartyControlLocked) return
    val target = positionMs.coerceIn(0L, draft.durationMs)
    pendingPreviewSeekPosition = null
    seekPlaybackTo(target, SeekParameters.EXACT, exact = true)
    updatePlaybackTimeline(currentPosition = target)
    scheduleProgressSyncAfterSeek()
    publishPartyPlayback(positionMs = target, paused = true)
}

/** Play a short lead-in, skip the draft interval, then play its short tail. */
internal fun PlayerRuntimeController.testSegment() {
    val draft = _uiState.value.segmentDraft ?: return
    val end = draft.endMs ?: return
    val file = segmentFile ?: return
    if (draft.sending || draft.received || isPartyControlLocked || file != currentSegmentFile() ||
        segmentTarget?.submission(draft.kind, draft.startMs, end, draft.durationMs) == null) return
    val plan = SegmentPreviewPlan.create(draft.startMs, end, draft.durationMs) ?: return

    segmentPreviewJob?.cancel()
    segmentPreviewSession = SegmentPreviewSession(
        plan = plan,
        phase = SegmentPreviewPhase.SEEKING_TO_PREROLL,
        startedAtElapsedMs = SystemClock.elapsedRealtime()
    )
    hideControlsJob?.cancel()
    pendingPreviewSeekPosition = null
    setPlaybackPaused(true)
    _uiState.update { it.copy(segmentPreviewActive = true, playbackEnded = false, showControls = false) }
    seekPlaybackTo(plan.preRollStartMs, SeekParameters.EXACT, exact = true)
    updatePlaybackTimeline(currentPosition = plan.preRollStartMs)
    scheduleProgressSyncAfterSeek()
    publishPartyPlayback(positionMs = plan.preRollStartMs, paused = true)

    segmentPreviewJob = scope.launch {
        while (true) {
            val session = segmentPreviewSession ?: break
            val activeFile = segmentFile
            if (activeFile != file || activeFile != currentSegmentFile()) {
                cancelSegmentPreview()
                break
            }
            val position = currentPlaybackPositionMs()
            if (position != null) advanceSegmentPreview(position)
            val waiting = segmentPreviewSession ?: break
            if (waiting.phase == SegmentPreviewPhase.SEEKING_TO_PREROLL &&
                SystemClock.elapsedRealtime() - waiting.startedAtElapsedMs >= SEGMENT_PREVIEW_SEEK_TIMEOUT_MS) {
                cancelSegmentPreview()
                break
            }
            kotlinx.coroutines.delay(100L)
        }
    }
}

private fun PlayerRuntimeController.advanceSegmentPreview(positionMs: Long) {
    val session = segmentPreviewSession ?: return
    when (session.plan.action(session.phase, positionMs)) {
        SegmentPreviewAction.WAIT -> Unit
        SegmentPreviewAction.START_PLAYING -> {
            segmentPreviewSession = session.copy(phase = SegmentPreviewPhase.BEFORE_SEGMENT)
            setPlaybackPaused(false)
            publishPartyPlayback(positionMs = session.plan.preRollStartMs, paused = false)
        }
        SegmentPreviewAction.SKIP_SEGMENT -> {
            segmentPreviewSession = session.copy(phase = SegmentPreviewPhase.AFTER_SEGMENT)
            seekPlaybackTo(session.plan.endMs, SeekParameters.EXACT, exact = true)
            updatePlaybackTimeline(currentPosition = session.plan.endMs)
            scheduleProgressSyncAfterSeek()
            publishPartyPlayback(positionMs = session.plan.endMs, paused = false)
        }
        SegmentPreviewAction.FINISH -> finishSegmentPreview()
    }
}

private fun PlayerRuntimeController.finishSegmentPreview() {
    setPlaybackPaused(true)
    publishPartyPlayback(paused = true)
    segmentPreviewJob = null
    segmentPreviewSession = null
    _uiState.update { it.copy(segmentPreviewActive = false, playbackEnded = false, showControls = true) }
}

internal fun PlayerRuntimeController.cancelSegmentPreview() {
    if (segmentPreviewSession == null && !_uiState.value.segmentPreviewActive) return
    setPlaybackPaused(true)
    publishPartyPlayback(paused = true)
    segmentPreviewJob?.cancel()
    segmentPreviewJob = null
    segmentPreviewSession = null
    _uiState.update { it.copy(segmentPreviewActive = false, playbackEnded = false, showControls = true) }
}

internal fun PlayerRuntimeController.submitSegment(confirmRetry: Boolean) {
    val draft = _uiState.value.segmentDraft ?: return
    val end = draft.endMs ?: return
    if (draft.sending || draft.received || isPartyControlLocked || segmentFile != currentSegmentFile()) return
    if (draft.status == SegmentStatus.UNCERTAIN && !confirmRetry) return
    val body = segmentTarget?.submission(draft.kind, draft.startMs, end, draft.durationMs)
    if (body == null) {
        _uiState.update { it.copy(segmentDraft = it.segmentDraft?.copy(
            sending = false, status = SegmentStatus.INVALID, localSaved = false
        )) }
        return
    }
    fun status(value: SegmentStatus, localSaved: Boolean) {
        if (localSaved) {
            val type = when (body.segment) {
                "credits" -> if (body.type == "movie") "movie-credits" else "outro"
                else -> body.segment
            }
            val category = segmentCategory(type)
            val local = SkipInterval(body.start / 1000.0, body.end / 1000.0, type,
                provider = "mkbtv-local", automatic = true)
            if (category != null) localSegmentOverrideUpdates[category] = local
            localSegmentOverrides = com.nuvio.tv.data.repository.mergeSegmentSources(
                localSegmentOverrideUpdates.values.toList(), localSegmentOverrides
            )
            updateEditionSkipIntervals()
        }
        _uiState.update { it.copy(segmentDraft = it.segmentDraft?.copy(
            sending = false, status = value, localSaved = localSaved
        )) }
    }
    val generation = segmentFileGeneration
    _uiState.update { it.copy(segmentDraft = draft.copy(sending = true, status = null)) }
    segmentSubmitJob = scope.launch {
        val result = skipIntroRepository.submit(profileId, body, confirmRetry)
        if (generation == segmentFileGeneration && segmentFile == currentSegmentFile()) status(result.status, result.localSaved)
    }
}
