package com.nuvio.tv.core.sync

import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToLong

/** Samples engine positions. Preview/scrub positions and UTC clock adjustments never add viewing time. */
internal class PlaybackMeasurement(
    private val emit: (HouseholdMedia, MeasuredPlayback) -> Unit
) {
    private var media: HouseholdMedia? = null
    // Engine source identity is used only in memory to break sessions at a file change.
    private var source: String? = null
    private var sessionId = ""
    private var previousMedia: HouseholdMedia? = null
    private var previousFile: String? = null
    private var previousSessionOnSwitch: String? = null
    private var startedAt = 0L
    private var position = 0L
    private var duration = 0L
    private var elapsed = 0L
    private var speed = 1f
    private var active = false
    private var activeMs = 0L
    private var checkpoint = 0L
    private var sequence = 0
    private var completed = false
    private val ranges = mutableListOf<LongRange>()

    val activeSessionId: String? get() = sessionId.takeIf { media != null }

    fun sample(
        key: HouseholdMedia?, file: String, positionMs: Long, durationMs: Long,
        playing: Boolean, playbackSpeed: Float, nowElapsed: Long, utc: Long
    ) {
        val replay = completed && playing && positionMs <= 30_000 && position > 30_000
        if (key != media || file != source || replay || ranges.size >= 4095) finish(utc)
        if (key == null || durationMs <= 0) return
        val current = positionMs.coerceIn(0L, durationMs)
        if (media == null) {
            if (!playing) return
            previousSessionOnSwitch = sessionId.takeIf { previousMedia == key && previousFile != file }
            media = key
            source = file
            sessionId = UUID.randomUUID().toString()
            startedAt = utc
            activeMs = 0
            sequence = 0
            completed = false
            ranges.clear()
        }
        val dt = nowElapsed - elapsed
        val distance = current - position
        val expected = dt * speed.toDouble()
        val continuous = active && dt in 1..10_000 && distance > 0 &&
            abs(distance - expected) <= maxOf(300.0, expected * 0.30)
        if (continuous) {
            // At a pause/buffer boundary the engine may have stopped between samples.
            activeMs += if (playing) dt else minOf(dt, (distance / speed.toDouble()).roundToLong())
            merge(position, current)
        }
        val discontinuity = active && distance != 0L && !continuous
        val transition = playing != active
        active = playing
        elapsed = nowElapsed
        speed = playbackSpeed.takeIf { it.isFinite() && it > 0 } ?: 1f
        position = current
        duration = maxOf(durationMs, ranges.lastOrNull()?.last ?: 0L)
        if (sequence == 0 || transition || discontinuity || (active && nowElapsed - checkpoint >= 30_000)) {
            write(utc, false)
        }
    }

    private fun merge(start: Long, end: Long) {
        var index = ranges.binarySearchBy(start) { it.first }.let { if (it < 0) -it - 1 else it }
        if (index > 0 && ranges[index - 1].last >= start) index--
        var low = start
        var high = end
        while (index < ranges.size && ranges[index].first <= high) {
            val previous = ranges.removeAt(index)
            low = minOf(low, previous.first)
            high = maxOf(high, previous.last)
        }
        ranges.add(index, low..high)
    }

    fun interrupt(utc: Long, positionMs: Long? = null, nowElapsed: Long = elapsed) {
        val key = media ?: return
        val file = source ?: return
        if (active && positionMs != null) {
            sample(key, file, positionMs, duration, false, speed, nowElapsed, utc)
        } else if (active) {
            active = false
            write(utc, false)
        }
    }

    fun complete(utc: Long) {
        if (media != null && !completed) {
            completed = true
            active = false
            write(utc, false)
        }
    }

    fun finish(utc: Long) {
        if (media != null) {
            // Exiting during credits can complete a title under the existing Nuvio threshold.
            if (activeMs > 0 && duration > 0L && position.toDouble() / duration >= com.nuvio.tv.domain.model.WatchProgress.COMPLETED_THRESHOLD) completed = true
            write(utc, true)
            previousMedia = media
            previousFile = source
        }
        media = null
        source = null
        active = false
    }

    private fun write(utc: Long, ended: Boolean) {
        val key = media ?: return
        checkpoint = elapsed
        emit(key, MeasuredPlayback(sessionId, ++sequence, startedAt, maxOf(utc, startedAt), activeMs,
            position, duration, ranges.map { listOf(it.first, it.last) }, ended, completed, previousSessionOnSwitch))
    }
}
