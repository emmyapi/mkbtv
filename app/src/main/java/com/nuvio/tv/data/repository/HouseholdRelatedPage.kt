package com.nuvio.tv.data.repository

import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import java.io.IOException
import kotlinx.coroutines.delay
import retrofit2.Response

internal data class HouseholdRelatedPage(
    val items: List<MetaPreview>, val nextSkip: Int, val hasMore: Boolean, val rowRevision: Long,
    val catalogSnapshot: String?
)

/** Reissue the exact page on a short transport or server interruption. */
internal suspend inline fun <T> fetchHouseholdPage(
    onFirstRetry: () -> Unit = {}, fetch: () -> Response<T>
): Response<T> {
    for (backoff in listOf(1_000L, 3_000L)) {
        try {
            val response = fetch()
            if (response.code() != 429 && response.code() !in 500..599) return response
            response.errorBody()?.close()
        } catch (_: IOException) {
            // A missing response leaves the cursor valid.
        }
        if (backoff == 1_000L) onFirstRetry()
        delay(backoff)
    }
    return fetch()
}

// Send public title facts only. Keep the provider's original card, artwork and addon URLs on TV.
@JsonClass(generateAdapter = true)
internal data class RelatedTitle(
    val id: String, val type: String, val name: String, val genres: List<String>,
    @Json(name = "imdb_id") val imdbId: String?,
    @Json(name = "origin_country") val countries: List<String>,
    @Json(name = "original_language") val originalLanguage: String?
)

@JsonClass(generateAdapter = true)
internal data class RelatedRequest(
    val seed: RelatedTitle, val candidates: List<RelatedTitle>, val skip: Int, val generation: String?
)

private val publicTitleId = Regex("tt[0-9]{1,12}|tmdb:[1-9][0-9]{0,11}")

internal fun relatedTitle(
    id: String, imdbId: String?, type: ContentType, name: String, genres: List<String>, country: String?,
    originalLanguage: String? = null
): RelatedTitle? {
    val kind = when (type) {
        ContentType.MOVIE -> "movie"
        ContentType.SERIES, ContentType.TV -> "series"
        else -> return null
    }
    val imdb = imdbId?.takeIf { it.startsWith("tt") && publicTitleId.matches(it) }
    val publicId = id.takeIf(publicTitleId::matches) ?: imdb ?: return null
    if (name.isBlank()) return null
    return RelatedTitle(publicId, kind, name.take(255), genres.distinct().take(12),
        imdb, country.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).distinct().take(12), originalLanguage)
}

internal fun CatalogResponseDto.relatedPage(candidates: Map<Pair<String, String>, MetaPreview>, skip: Int): HouseholdRelatedPage? {
    val next = nextSkip ?: return null
    val more = hasMore ?: return null
    val revision = rowRevision ?: return null
    if (next < skip || (more && next == skip)) return null
    val items = metas.mapNotNull { card ->
        val kind = card?.type ?: return@mapNotNull null
        if (kind != "movie" && kind != "series") return@mapNotNull null
        card.id?.let { candidates[kind to it] } ?: card.imdbId?.let { candidates[kind to it] }
            ?: card.toDomainOrNull(kind)
    }
    return HouseholdRelatedPage(items, next, more, revision, catalogSnapshot)
}
