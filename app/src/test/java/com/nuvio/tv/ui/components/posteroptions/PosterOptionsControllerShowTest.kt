package com.nuvio.tv.ui.components.posteroptions

import android.util.Log
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class PosterOptionsControllerShowTest {

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private val library = mockk<LibraryRepository>(relaxed = true) {
        every { observeLocalMembership(any()) } returns flowOf(emptySet())
    }
    private val progress = mockk<WatchProgressRepository>(relaxed = true) {
        every { isWatched(any(), any(), any(), any()) } returns flowOf(false)
    }
    private val tmdb = mockk<TmdbService>(relaxed = true)
    private val controller = PosterOptionsController(
        libraryRepository = library,
        watchProgressRepository = progress,
        metaRepository = mockk(relaxed = true),
        watchedSeriesStateHolder = mockk<WatchedSeriesStateHolder> {
            every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet())
        },
        tmdbService = tmdb,
        profileManager = mockk { every { activeProfileId } returns MutableStateFlow(1) }
    )

    @Test
    fun `opening a title reads its native membership and watched state independently`() = runTest {
        val raw = "tmdb:12345"
        val imdb = "tt0987654"
        coEvery { tmdb.tmdbToImdb(12345, "movie") } returns imdb
        every { library.observeLocalMembership(match { it.itemId == raw && it.imdbId == imdb && it.tmdbId == 12345 }) } returns
            flowOf(setOf("local:playlist:1"))
        every { progress.isWatched("tt1234567", any(), any(), any()) } returns flowOf(true)
        controller.bind(backgroundScope)

        controller.show(samplePreview(raw), addonBaseUrl = null)
        runCurrent()
        assertEquals(imdb, controller.state.value.target?.id)
        assertEquals(true, controller.state.value.isInLibrary)
        assertEquals(false, controller.state.value.isWatched)

        controller.show(samplePreview(), addonBaseUrl = null)
        runCurrent()
        assertEquals("tt1234567", controller.state.value.target?.id)
        assertEquals(false, controller.state.value.isInLibrary)
        assertEquals(true, controller.state.value.isWatched)
    }

    @Test
    fun `a slow lookup cannot replace the next title's actions`() = runTest {
        coEvery { tmdb.tmdbToImdb(111, "movie") } coAnswers {
            delay(50)
            "tt0000001"
        }
        coEvery { tmdb.tmdbToImdb(222, "movie") } returns "tt0000002"
        controller.bind(backgroundScope)
        controller.show(samplePreview("tmdb:111"), addonBaseUrl = null)
        runCurrent()
        controller.show(samplePreview("tmdb:222"), addonBaseUrl = null)
        advanceTimeBy(51)
        runCurrent()
        assertEquals("tt0000002", controller.state.value.target?.id)
        assertEquals(false, controller.state.value.isInLibrary)
        assertEquals(false, controller.state.value.isWatched)
    }

    private fun samplePreview(id: String = "tt1234567"): MetaPreview = MetaPreview(
        id = id,
        type = ContentType.MOVIE,
        name = "Sample Movie",
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList()
    )
}
