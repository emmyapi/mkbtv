package com.nuvio.tv.data.repository

import com.nuvio.tv.data.remote.api.TheIntroDbApi
import com.nuvio.tv.data.remote.api.SegmentSubmission
import com.nuvio.tv.data.remote.api.SegmentOverridesRequest
import com.nuvio.tv.data.remote.api.AnimeSkipEpisode
import com.nuvio.tv.data.remote.api.AnimeSkipTimestamp
import com.nuvio.tv.data.remote.api.IntroDbSegment
import com.nuvio.tv.data.remote.api.IntroDbSegmentsResponse
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

data class SkipInterval(
    val startTime: Double, // seconds
    val endTime: Double,   // seconds
    val type: String,      // intro/op, recap, outro/ed, movie-credits, post-credits
    val provider: String,
    val automatic: Boolean = provider == "chapters",
    val confidence: Double? = null,
    val submissions: Int? = null,
    val groupDurationMs: Long? = null
)

internal data class SegmentSubmitResult(val status: SegmentStatus, val localSaved: Boolean)

internal fun IntroDbSegmentsResponse.toSkipIntervals(movie: Boolean): List<SkipInterval> {
    if (!movie) return listOfNotNull(
        intro.toSkipIntervalOrNull("intro"),
        recap.toSkipIntervalOrNull("recap"),
        outro.toSkipIntervalOrNull("outro")
    )
    val credits = outro.toSkipIntervalOrNull("movie-credits")
    val scene = postCredits.toSkipIntervalOrNull("post-credits")
    // Skipping credits must not also skip the post-credits scene.
    val safeCredits = if (credits != null && scene != null &&
        scene.startTime < credits.endTime && scene.endTime > credits.startTime
    ) {
        credits.copy(endTime = scene.startTime).takeIf { it.endTime > it.startTime }
    } else credits
    return listOfNotNull(intro.toSkipIntervalOrNull("intro"), recap.toSkipIntervalOrNull("recap"), safeCredits, scene)
}

private fun IntroDbSegment?.toSkipIntervalOrNull(type: String): SkipInterval? {
    if (this == null) return null
    val start = startSec ?: startMs?.let { it / 1000.0 } ?: return null
    val end = endSec ?: endMs?.let { it / 1000.0 } ?: return null
    if (!start.isFinite() || !end.isFinite() || start < 0 || end <= start) return null
    return SkipInterval(startTime = start, endTime = end, type = type, provider = "introdb",
        confidence = confidence, submissions = submissionCount)
}

@Singleton
class SkipIntroRepository @Inject constructor(
    private val simklResolver: SimklIdResolver,
    private val primary: TheIntroDbApi,
    private val discovery: DiscoverSearchApi
) {
    internal suspend fun primarySegments(target: SegmentMedia, duration: Long): EditionSegments =
        try {
            primary.media(target.imdb, target.tmdb, target.tvdb, target.season, target.episode, duration)
                .body()?.segmentsFor(target, duration) ?: EditionSegments()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            EditionSegments()
        }

    internal suspend fun localSegments(profileId: Int, target: SegmentMedia, duration: Long): List<SkipInterval> =
        discovery.localSegmentOverrides(profileId, SegmentOverridesRequest(
            type = target.type,
            imdb = target.imdb,
            tvdb = target.tvdb,
            tmdb = target.tmdb,
            season = target.season,
            episode = target.episode,
            duration = duration
        )).mapNotNull { local ->
            val type = when (local.segment) {
                "intro" -> "intro"
                "recap" -> "recap"
                "credits" -> if (target.type == "movie") "movie-credits" else "outro"
                else -> return@mapNotNull null
            }
            if (local.start !in 0 until local.end || local.start >= duration) return@mapNotNull null
            val end = local.end.coerceAtMost(duration)
            if (end <= local.start) return@mapNotNull null
            SkipInterval(local.start / 1000.0, end / 1000.0, type,
                provider = "mkbtv-local", automatic = true)
        }

    internal suspend fun submit(
        profileId: Int, body: SegmentSubmission, confirmRetry: Boolean
    ): SegmentSubmitResult = discovery.submitSegment(profileId, body, confirmRetry)

    internal suspend fun submit(profileId: Int, body: SegmentSubmission): SegmentStatus =
        discovery.submitSegment(profileId, body, confirmRetry = false).status

    internal suspend fun resolveAnimeTarget(id: String, episode: Int): SegmentMedia? {
        val parts = id.split(':')
        val animeId = parts.getOrNull(1) ?: return null
        val mapping = simklResolver.resolveEpisodeTvdb(parts[0], animeId, episode) ?: return null
        // Simkl returns coordinates in TVDB's numbering. An IMDb ID would tell TheIntroDB
        // to convert those same numbers from IMDb order a second time.
        val tvdb = simklResolver.resolveIds(parts[0], animeId)?.tvdbId ?: return null
        return SegmentMedia.resolve(false, mapping.first, mapping.second, "tvdb:$tvdb")
    }
}

/**
 * A show can hold several community entries for the same episode number, some of them incomplete.
 * Pick the entry covering the most segment categories (opening / ending / recap), then the one
 * with the most segments; on a tie the earlier entry wins.
 */
internal fun List<AnimeSkipEpisode>.bestAnimeSkipIntervals(): List<SkipInterval> =
    map { it.timestamps.orEmpty().toAnimeSkipIntervals(it.baseDuration) }
        .filter { it.isNotEmpty() }
        .maxWithOrNull(
            compareBy<List<SkipInterval>>(
                { intervals -> intervals.mapNotNull { segmentCategory(it.type) }.toSet().size },
                { it.size }
            )
        )
        .orEmpty()

/**
 * Anime-Skip timestamps only mark where a segment starts; each one ends where the next begins.
 * The last timestamp has no known end. Only an ending may run to the end of the episode, and only
 * when it starts in the second half of it (if the duration is known); an open-ended intro or recap
 * is dropped, since stretching it would skip the whole episode.
 */
internal fun List<AnimeSkipTimestamp>.toAnimeSkipIntervals(baseDuration: Double? = null): List<SkipInterval> {
    val sorted = sortedBy { it.at }
    return sorted.mapIndexedNotNull { i, ts ->
        val type = when (ts.type.name.lowercase()) {
            "intro", "new intro" -> "op"
            "credits", "new credits" -> "ed"
            "mixed intro" -> "mixed-op"
            "mixed credits" -> "mixed-ed"
            "recap" -> "recap"
            else -> return@mapIndexedNotNull null
        }
        val next = sorted.getOrNull(i + 1)
        val endTime = when {
            next != null -> next.at.takeIf { it > ts.at } ?: return@mapIndexedNotNull null
            segmentCategory(type) == "ending" && (baseDuration == null || ts.at >= baseDuration / 2) ->
                Double.MAX_VALUE
            else -> return@mapIndexedNotNull null
        }
        SkipInterval(startTime = ts.at, endTime = endTime, type = type, provider = "animeskip")
    }
}

internal fun segmentCategory(type: String): String? = when (type.lowercase()) {
    "intro", "op", "mixed-op" -> "opening"
    "outro", "ed", "mixed-ed", "credits", "ending", "movie-credits" -> "ending"
    "recap" -> "recap"
    else -> null
}

enum class SegmentStatus { SENT, LOCAL_UPDATED, UNAVAILABLE, LOCKED, INVALID, REJECTED, CONFLICT, RATE_LIMIT, UNCERTAIN }
