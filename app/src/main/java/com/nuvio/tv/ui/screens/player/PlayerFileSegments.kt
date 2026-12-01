package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.repository.SegmentKind
import com.nuvio.tv.data.repository.SegmentMedia
import com.nuvio.tv.data.repository.SubmissionResult
import com.nuvio.tv.data.repository.checkEdition
import com.nuvio.tv.data.repository.EditionSegments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class SegmentFile(val url: String, val video: String?, val season: Int?, val episode: Int?, val duration: Long)

// Lives exclusively in the controller's unsaved StateFlow. Its lifetime ends with this file.
data class SegmentDraft(
    val startMs: Long,
    val endMs: Long? = null,
    val durationMs: Long,
    val kind: SegmentKind = SegmentKind.INTRO,
    val sending: Boolean = false,
    val status: SegmentStatus? = null
) {
    val received: Boolean get() = status == SegmentStatus.SENT || status == SegmentStatus.SENT_KEY_UNSAVED
}

enum class SegmentStatus {
    SENT, SENT_KEY_UNSAVED, KEY_REQUIRED, KEY_REJECTED, LOCKED, INVALID, REJECTED, CONFLICT, RATE_LIMIT, UNCERTAIN, KEY_STORAGE
}

internal fun PlayerRuntimeController.invalidateFileSegments() {
    segmentFileGeneration++
    segmentLookupJob?.cancel()
    segmentSubmitJob?.cancel()
    segmentFile = null
    segmentTarget = null
    segmentResumeAfterDialog = false
    apiSkipIntervals = emptyList()
    skipIntervals = emptyList()
    autoSkippedIntervalKeys.clear()
    _uiState.update { it.copy(canMarkSegment = false, segmentDraft = null,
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
            val primary = target?.let { skipIntroRepository.primarySegments(it, file.duration) } ?: EditionSegments()
            if (!current()) return@launch
            apiSkipIntervals = primary.intervals
            recomputeMergedSkipIntervals()
            val fallback = withTimeoutOrNull(15_000L) { skipIntroRepository.supplementary(target, effective, ep) }.orEmpty()
            if (!current()) return@launch
            apiSkipIntervals = primary.withFallback(fallback)
            recomputeMergedSkipIntervals()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep any already received intervals; provider failures must never interrupt playback.
        }
    }
}

internal fun PlayerRuntimeController.recomputeMergedSkipIntervals() {
    if (!skipIntroEnabled) return
    val duration = segmentFile?.duration ?: currentPlaybackDurationMs()
    if (duration <= 0) return
    val boundaries = skipDetectionChapters.map { it.startMs }
    val api = apiSkipIntervals.mapNotNull {
        val interval = if (it.endTime == Double.MAX_VALUE) it.copy(endTime = duration / 1000.0) else it
        interval.takeIf { v -> v.startTime >= 0 && v.endTime > v.startTime && v.endTime * 1000 <= duration + 0.5 }
            ?.checkEdition(duration, boundaries)
    }
    skipIntervals = mergeSkipIntervals(api, chapterSkipIntervals, isMovie = contentType.equals("movie", true))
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
    _uiState.update { it.copy(segmentDraft = draft.copy(kind = kind, startMs = start.coerceIn(0, draft.durationMs),
        endMs = end.coerceIn(0, draft.durationMs), status = draft.status?.takeIf { value -> value == SegmentStatus.UNCERTAIN } )) }
}

internal fun PlayerRuntimeController.submitSegment(enteredKey: String, confirmRetry: Boolean) {
    val draft = _uiState.value.segmentDraft ?: return
    val end = draft.endMs ?: return
    if (draft.sending || draft.received || isPartyControlLocked || segmentFile != currentSegmentFile()) return
    if (draft.status == SegmentStatus.UNCERTAIN && !confirmRetry) return
    fun status(value: SegmentStatus) {
        _uiState.update { it.copy(segmentDraft = it.segmentDraft?.copy(sending = false, status = value)) }
    }
    val body = segmentTarget?.submission(draft.kind, draft.startMs, end, draft.durationMs)
    if (body == null) { status(SegmentStatus.INVALID); return }
    val generation = segmentFileGeneration
    _uiState.update { it.copy(segmentDraft = draft.copy(sending = true, status = null)) }
    segmentSubmitJob = scope.launch {
        try {
            val key = enteredKey.trim().ifEmpty {
                withContext(Dispatchers.IO) { skipIntroRepository.credentials.read(profileId) }.orEmpty()
            }
            if (generation != segmentFileGeneration || segmentFile != currentSegmentFile()) return@launch
            if (key.isEmpty()) { status(SegmentStatus.KEY_REQUIRED); return@launch }
            if (key.length > 512 || key.any { it.code !in 33..126 }) { status(SegmentStatus.KEY_REJECTED); return@launch }
            val result = skipIntroRepository.submit(key, body)
            if (generation != segmentFileGeneration || segmentFile != currentSegmentFile()) return@launch
            if (result == SubmissionResult.SENT && enteredKey.isNotBlank()) {
                // Receipt is authoritative even when saving the local key fails.
                try { withContext(Dispatchers.IO) { skipIntroRepository.credentials.save(profileId, key) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { status(SegmentStatus.SENT_KEY_UNSAVED); return@launch }
            }
            status(SegmentStatus.valueOf(result.name))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            status(SegmentStatus.KEY_STORAGE)
        }
    }
}
