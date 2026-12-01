package com.nuvio.tv.data.repository

import com.nuvio.tv.data.remote.api.SegmentSubmission
import com.nuvio.tv.data.remote.api.TheIntroDbInterval
import com.nuvio.tv.data.remote.api.TheIntroDbMedia
import kotlin.math.abs

internal data class SegmentMedia(
    val imdb: String?, val tmdb: Int?, val tvdb: Int?,
    val season: Int?, val episode: Int?
) {
    val type: String get() = if (episode == null) "movie" else "tv"

    companion object {
        private val imdbPattern = Regex("tt[0-9]{7,8}")

        fun resolve(movie: Boolean, season: Int?, episode: Int?, vararg ids: String?): SegmentMedia? {
            if (!movie && (season == null || season !in 0..9999 || episode == null || episode !in 0..10000)) return null
            val s = season.takeUnless { movie }
            val e = episode.takeUnless { movie }
            for (id in ids.filterNotNull()) {
                val parts = id.split(':')
                if (parts[0].matches(imdbPattern)) return SegmentMedia(parts[0], null, null, s, e)
                val n = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..100_000_000 } ?: continue
                when (parts[0]) {
                    "tvdb" -> return SegmentMedia(null, null, n, s, e)
                    "tmdb" -> return SegmentMedia(null, n, null, s, e)
                }
            }
            return null
        }
    }

    fun submission(kind: SegmentKind, start: Long, end: Long, duration: Long): SegmentSubmission? {
        if (duration !in 300_000..21_600_000 || start !in 0 until end || end > duration ||
            end - start !in 5_000..kind.maximumMs) return null
        return SegmentSubmission(type, kind.wire, imdb, tmdb, tvdb, season, episode, start, end, duration)
    }
}

enum class SegmentKind(val wire: String, val maximumMs: Long) {
    RECAP("recap", 1_200_000), INTRO("intro", 300_000), CREDITS("credits", 1_800_000)
}

internal data class EditionSegments(
    val intervals: List<SkipInterval> = emptyList(),
    val absent: Set<String> = emptySet()
) {
    fun withFallback(fallback: List<SkipInterval>): List<SkipInterval> =
        mergeSegmentSources(intervals, fallback.filterNot { (segmentCategory(it.type) ?: it.type) in absent })
}

internal fun TheIntroDbMedia.segmentsFor(target: SegmentMedia, duration: Long): EditionSegments {
    if (duration <= 0 || target.type != type || target.season != season || target.episode != episode ||
        tvdb <= 0 || (target.tvdb != null && target.tvdb != tvdb)) return EditionSegments()
    // The server can return a popular, unrelated cut when no group is within five minutes.
    if (groupDuration == null || groupDuration <= 0 || abs(groupDuration - duration) > 300_000) return EditionSegments()
    val absent = mutableSetOf<String>()
    fun intervals(items: List<TheIntroDbInterval>, type: String, openStart: Boolean): List<SkipInterval> {
        // An omitted category has no observations. Explicit zero boundaries describe an
        // absent category for this release. A positive or malformed row cannot confirm absence.
        if (abs(groupDuration - duration) <= 1_000 && items.isNotEmpty() && items.all {
                (it.start ?: 0L) == 0L && (it.end ?: 0L) == 0L && (it.submissions ?: 0) > 0
            }) {
            absent.add(segmentCategory(type) ?: type)
        }
        return items.mapNotNull { item ->
            val start = item.start ?: if (openStart) 0L else return@mapNotNull null
            val end = item.end ?: if (!openStart) duration else return@mapNotNull null
            if (start !in 0 until end || end > duration || (item.end == null && start == 0L)) return@mapNotNull null
            SkipInterval(start / 1000.0, end / 1000.0, type, "theintrodb",
                confidence = item.confidence, submissions = item.submissions, groupDurationMs = groupDuration)
        }
    }
    val marks = intervals(intro, "intro", true) + intervals(recap, "recap", true) +
        intervals(credits, if (type == "movie") "movie-credits" else "outro", false) +
        intervals(preview, "preview", false)
    return EditionSegments(marks, absent)
}

// Equal running times can still describe different cuts. Require independent boundaries from
// this file before a community interval can seek automatically (or leave the app).
internal fun SkipInterval.checkEdition(duration: Long, chapters: List<Long>): SkipInterval {
    if (provider != "theintrodb") return this
    val group = groupDurationMs ?: return this
    val start = (startTime * 1000).toLong()
    val end = (endTime * 1000).toLong()
    fun chapterAt(ms: Long) = chapters.any { it in 1 until duration && abs(it - ms) <= 500 }
    val aligned = (start == 0L || chapterAt(start)) && (end == duration || chapterAt(end)) &&
        (chapterAt(start) || chapterAt(end))
    return copy(automatic = abs(duration - group) <= 1_000 && (confidence ?: 0.0) in 0.9..1.0 &&
        (submissions ?: 0) >= 3 && aligned)
}

internal fun mergeSegmentSources(vararg sources: List<SkipInterval>): List<SkipInterval> {
    val categories = mutableSetOf<String>()
    return buildList {
        for (source in sources) {
            for ((category, intervals) in source.groupBy { segmentCategory(it.type) ?: it.type }) {
                if (categories.add(category)) addAll(intervals)
            }
        }
    }
}
