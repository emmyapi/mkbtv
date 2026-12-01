package com.nuvio.tv.data.repository

import com.nuvio.tv.data.remote.api.TheIntroDbApi
import com.nuvio.tv.data.remote.api.SegmentSubmission
import com.nuvio.tv.data.local.AnimeSkipSettingsDataStore
import com.nuvio.tv.data.remote.api.AniSkipApi
import com.nuvio.tv.data.remote.api.AnimeSkipApi
import com.nuvio.tv.data.remote.api.AnimeSkipRequest
import com.nuvio.tv.data.remote.api.AnimeSkipEpisode
import com.nuvio.tv.data.remote.api.AnimeSkipTimestamp
import com.nuvio.tv.data.remote.api.IntroDbApi
import com.nuvio.tv.data.remote.api.IntroDbSegment
import com.nuvio.tv.data.remote.api.IntroDbSegmentsResponse
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull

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
    private val introDbApi: IntroDbApi,
    private val aniSkipApi: AniSkipApi,
    private val animeSkipApi: AnimeSkipApi,
    private val simklResolver: SimklIdResolver,
    private val animeSkipSettingsDataStore: AnimeSkipSettingsDataStore,
    private val primary: TheIntroDbApi,
    internal val credentials: SegmentCredentials
) {
    private val animeSkipShowIdCache = ConcurrentHashMap<String, String>()

    internal suspend fun primarySegments(target: SegmentMedia, duration: Long): EditionSegments =
        try {
            primary.media(target.imdb, target.tmdb, target.tvdb, target.season, target.episode, duration)
                .body()?.segmentsFor(target, duration) ?: EditionSegments()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            EditionSegments()
        }

    internal suspend fun submit(key: String, body: SegmentSubmission): SubmissionResult =
        try {
            val reply = primary.submit("Bearer $key", body)
            val receipt = reply.body()
            when {
                reply.isSuccessful && receipt?.ok == true && receipt.submissions.any { it.id.isNotBlank() } ->
                    SubmissionResult.SENT
                reply.code() == 401 -> SubmissionResult.KEY_REJECTED
                reply.code() == 403 -> SubmissionResult.LOCKED
                reply.code() == 409 -> SubmissionResult.CONFLICT
                reply.code() == 429 -> SubmissionResult.RATE_LIMIT
                reply.code() in listOf(400, 422) -> SubmissionResult.REJECTED
                else -> SubmissionResult.UNCERTAIN
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SubmissionResult.UNCERTAIN
        }

    internal suspend fun resolveAnimeTarget(id: String, episode: Int): SegmentMedia? {
        val parts = id.split(':')
        val animeId = parts.getOrNull(1) ?: return null
        val mapping = simklResolver.resolveEpisodeTvdb(parts[0], animeId, episode) ?: return null
        // Simkl returns coordinates in TVDB's numbering. An IMDb ID would tell TheIntroDB
        // to convert those same numbers from IMDb order a second time.
        val tvdb = simklResolver.resolveIds(parts[0], animeId)?.tvdbId ?: return null
        return SegmentMedia.resolve(false, mapping.first, mapping.second, "tvdb:$tvdb")
    }

    internal suspend fun supplementary(target: SegmentMedia?, videoId: String, episode: Int?): List<SkipInterval> =
        coroutineScope {
            val legacy = async { target?.let { fetchFromIntroDb(it) } }
            val anime = async {
                if (episode == null || target?.type == "movie") return@async emptyList()
                val parts = videoId.split(':')
                val directAnime = parts.first() in listOf("mal", "kitsu") && parts.size >= 2
                val ids = if (directAnime) simklResolver.resolveIds(parts[0], parts[1]) else {
                    val imdb = target?.imdb ?: return@async emptyList()
                    simklResolver.resolveIdsForImdbEpisode(imdb, target.season ?: return@async emptyList(), episode)
                }
                val animeEpisode = when {
                    directAnime -> parts.getOrNull(2)?.toIntOrNull() ?: episode
                    ids != null -> simklResolver.getEpisodeMapping(ids.simklId, ids.type)
                        .firstOrNull { it.tvdbSeason == target?.season && it.tvdbEpisode == episode }?.animeEpisode ?: episode
                    else -> episode
                }
                val mal = if (directAnime && parts[0] == "mal") parts[1] else ids?.mal
                val ani = async { mal?.let { fetchFromAniSkip(it, animeEpisode) }.orEmpty() }
                val other = ids?.anilist?.let { fetchFromAnimeSkip(it, animeEpisode, null) }.orEmpty()
                mergeSegmentSources(ani.await(), other)
            }
            val known = legacy.await()
            val lowerPriority = anime.await().filterNot { segmentCategory(it.type) in known?.absent.orEmpty() }
            mergeSegmentSources(known?.intervals.orEmpty(), lowerPriority)
        }

    // A successful explicit no_* blocks a lower-priority community guess in that category.
    // Unknown categories and failed requests leave that category available.
    private data class LegacySegments(val intervals: List<SkipInterval>, val absent: Set<String>)

    private suspend fun fetchFromIntroDb(target: SegmentMedia): LegacySegments? {
        val imdb = target.imdb ?: return null
        return try {
            val movie = target.type == "movie"
            val data = introDbApi.getSegments(imdb, target.season, target.episode, true.takeIf { movie }).body()
                ?: return null
            if (data.imdbId != imdb || data.isMovie != movie ||
                (!movie && (data.season != target.season || data.episode != target.episode))) return null
            val absent = buildSet {
                if (data.noIntro) add("opening")
                if (data.noRecap) add("recap")
                if (data.noOutro) add("ending")
            }
            LegacySegments(data.toSkipIntervals(movie).filterNot { segmentCategory(it.type) in absent }, absent)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchFromAniSkip(malId: String, episode: Int): List<SkipInterval> {
        return try {
            val types = listOf("op", "ed", "recap", "mixed-op", "mixed-ed")
            val response = aniSkipApi.getSkipTimes(malId, episode, types)
            if (response.isSuccessful && response.body()?.found == true) {
                response.body()!!.results?.map { result ->
                    SkipInterval(
                        startTime = result.interval.startTime,
                        endTime = result.interval.endTime,
                        type = result.skipType,
                        provider = "aniskip"
                    )
                } ?: emptyList()
            } else emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    // season: null when anilistId is season-specific; pass season number when using fallback ID
    private suspend fun fetchFromAnimeSkip(anilistId: String, episode: Int, season: Int?): List<SkipInterval> {
        val clientId = animeSkipSettingsDataStore.clientId.firstOrNull()?.trim()
        if (clientId.isNullOrBlank()) return emptyList()
        val enabled = animeSkipSettingsDataStore.enabled.firstOrNull() ?: false
        if (!enabled) return emptyList()
        return try {
            val showIds = resolveAnimeSkipShowIds(anilistId, clientId)
            if (showIds.isEmpty()) return emptyList()

            for (showId in showIds) {
                val episodesResponse = animeSkipApi.query(
                    clientId = clientId,
                    body = AnimeSkipRequest(
                        query = "{ findEpisodesByShowId(showId: \"$showId\") { season number baseDuration timestamps { at type { name } } } }"
                    )
                )
                if (!episodesResponse.isSuccessful) continue

                val episodes = episodesResponse.body()?.data?.findEpisodesByShowId ?: continue
                val result = episodes
                    .filter { ep ->
                        ep.number?.toIntOrNull() == episode &&
                            (season == null || ep.season?.toIntOrNull() == season)
                    }
                    .bestAnimeSkipIntervals()
                if (result.isNotEmpty()) return result
            }
            emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun resolveAnimeSkipShowIds(anilistId: String, clientId: String): List<String> {
        animeSkipShowIdCache[anilistId]?.let { cached ->
            return if (cached == NO_ID) emptyList() else listOf(cached)
        }
        val showIds = try {
            animeSkipApi.query(
                clientId = clientId,
                body = AnimeSkipRequest(
                    query = "{ findShowsByExternalId(service: ANILIST, serviceId: \"$anilistId\") { id } }"
                )
            ).body()?.data?.findShowsByExternalId?.map { it.id } ?: emptyList()
        } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
        if (showIds.size == 1) animeSkipShowIdCache[anilistId] = showIds[0]
        else if (showIds.isEmpty()) animeSkipShowIdCache[anilistId] = NO_ID
        return showIds
    }

    companion object {
        private const val NO_ID = "__none__"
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

internal enum class SubmissionResult { SENT, KEY_REJECTED, LOCKED, REJECTED, CONFLICT, RATE_LIMIT, UNCERTAIN }
