package com.nuvio.tv.ui.screens.search

import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.ui.screens.home.heroMovie
import com.nuvio.tv.ui.components.movieReleaseBoundaries
import com.nuvio.tv.ui.components.showsCardBadge
import com.nuvio.tv.data.remote.dto.MetaPreviewDto
import com.nuvio.tv.data.repository.MovieRelease
import com.nuvio.tv.domain.model.DiscoverLocation
import com.nuvio.tv.domain.model.MovieDistributionDates
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchPresentationRulesTest {

    @Test
    fun `filtered screens wake once at the next active deadline or UTC midnight`() {
        val midnight = Instant.parse("2026-11-30T00:00:00Z")
        val first = midnight.plusSeconds(30)
        val second = first.plusSeconds(60)
        val deadlines = listOf(second, midnight.minusSeconds(5), first, first)
        assertEquals(midnight to first, movieReleaseBoundaries(midnight, deadlines))
        assertEquals(first to second, movieReleaseBoundaries(first, deadlines))
        assertEquals(second to midnight.plusSeconds(86400), movieReleaseBoundaries(second, deadlines))
        assertEquals(midnight to midnight.plusSeconds(86400), movieReleaseBoundaries(first, emptyList()))
    }

    @Test
    fun `series search badge is independent of the movie release filter`() {
        fun show(type: String, movies: Boolean = false, series: Boolean = true) =
            requireNotNull(MetaPreviewDto(id = "id", name = "Title").toDomainOrNull(type)).showsCardBadge(movies, series)
        assertTrue(show("series"))
        assertTrue(show("tv"))
        assertFalse(show("series", movies = true, series = false))
        assertFalse(show("movie"))
        assertTrue(show("movie", movies = true))
        assertFalse(show("channel", movies = true))
    }

    @Test
    fun `movie poster matches normal search evidence and the active Discover page`() {
        val movie = requireNotNull(MetaPreviewDto(id = "tt1", name = "Movie").toDomainOrNull("movie"))
            .copy(movieDistributionDates = MovieDistributionDates(null, "2001-01-01", confirmedHomeDate = "2001-01-01"))
        val current = MovieRelease("cinema", cinemaUntil = "2099-01-01", ageRating = "PG")
        val state = SearchUiState(movieReleases = mapOf("tt1" to current))
        for (window in ReleaseWindow.entries) {
            assertEquals("home", state.copy(discoverReleaseWindow = window).movieRelease(movie)?.status)
        }
        assertEquals(state.movieRelease(movie), movie.heroMovie()?.release(current))
        val bare = movie.copy(movieDistributionDates = null)
        assertEquals("cinema", state.movieRelease(bare)?.status)
        assertEquals("home", SearchUiState(discoverReleaseWindow = ReleaseWindow.CINEMA).movieRelease(bare)?.status)
    }

    @Test
    fun `one character remains in discover without becoming a submitted search`() {
        assertEquals("", submittedSearchQuery("a"))
        assertTrue(
            shouldShowDiscoverInSearch(
                discoverLocation = DiscoverLocation.IN_SEARCH,
                query = "a",
                submittedQuery = ""
            )
        )
    }

    @Test
    fun `minimum query leaves discover while live search is pending`() {
        assertEquals("ab", submittedSearchQuery(" ab "))
        assertFalse(
            shouldShowDiscoverInSearch(
                discoverLocation = DiscoverLocation.IN_SEARCH,
                query = "ab",
                submittedQuery = ""
            )
        )
    }

    @Test
    fun `discover location off never enters discover mode`() {
        assertFalse(
            shouldShowDiscoverInSearch(
                discoverLocation = DiscoverLocation.OFF,
                query = "",
                submittedQuery = ""
            )
        )
    }

    @Test
    fun `fresh Discover opens on Any All Any and Trending`() {
        val state = SearchUiState()
        assertEquals(listOf("any", "movie", "series"), discoverTypes)
        assertEquals("any", state.selectedDiscoverType)
        assertEquals("all", state.selectedDiscoverCatalogKey)
        assertEquals(null, state.selectedDiscoverGenre)
        assertEquals(DiscoverSort.TRENDING, state.discoverSort)
    }

    @Test
    fun `catalog menus expose only choices valid for the selected type`() {
        val streaming = listOf("all", "disney-plus", "netflix", "hbo", "prime-video", "hulu")
        fun keys(type: String) = DiscoverCatalogOption.entries.filter { it.availableFor(type) }.map { it.key }
        assertEquals(streaming, keys("any"))
        assertEquals(streaming + listOf("trending", "popular"), keys("movie"))
        assertEquals(keys("movie") + listOf("airing-today", "new-and-returning"), keys("series"))
    }
}
