package com.nuvio.tv.data.repository

import com.nuvio.tv.core.util.parseEpisodeReleaseLocalDate
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import java.time.ZoneOffset

internal fun savedReleaseInfo(type: ContentType, released: String?, releaseInfo: String?): String? {
    if (type != ContentType.MOVIE) return releaseInfo
    val date = parseEpisodeReleaseLocalDate(released, ZoneOffset.UTC) ?: return releaseInfo
    // Preserve the original year when the catalog date describes a much later edition.
    val year = extractYear(releaseInfo)
    return if (year != null && year < date.year - 1) releaseInfo else date.toString()
}

internal fun MetaPreview.toLibraryEntryInput(addonBaseUrl: String?, originalId: String = id): LibraryEntryInput {
    val parsedIds = parseContentIds(id)
    val original = parseContentIds(originalId)
    // The library renders as portrait. If the source MetaPreview was built for landscape
    // display (e.g. TMDB collection / more-like-this), its `poster` field holds the backdrop.
    // Prefer `rawPosterUrl` (the proper portrait) when available so the saved entry isn't a
    // stretched/cropped landscape inside a portrait card.
    val isLandscapeSource = posterShape == PosterShape.LANDSCAPE
    val portraitPoster = rawPosterUrl?.takeIf { it.isNotBlank() }
    val savedPoster = if (isLandscapeSource && portraitPoster != null) portraitPoster else poster
    val savedShape = if (isLandscapeSource) PosterShape.POSTER else posterShape
    val savedRelease = savedReleaseInfo(type, released, releaseInfo)
    return LibraryEntryInput(
        itemId = originalId,
        itemType = apiType,
        title = name,
        year = extractYear(savedRelease),
        traktId = parsedIds.trakt ?: original.trakt,
        simklId = parsedIds.simkl ?: original.simkl,
        imdbId = parsedIds.imdb ?: imdbId ?: original.imdb,
        tmdbId = parsedIds.tmdb ?: original.tmdb,
        poster = savedPoster,
        posterShape = savedShape,
        background = background,
        logo = logo,
        description = description,
        releaseInfo = savedRelease,
        imdbRating = imdbRating,
        ageRating = ageRating,
        status = status,
        movieDistributionDates = movieDistributionDates,
        genres = genres,
        addonBaseUrl = addonBaseUrl
    )
}
