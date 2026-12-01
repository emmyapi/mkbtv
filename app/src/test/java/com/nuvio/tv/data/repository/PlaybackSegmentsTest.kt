package com.nuvio.tv.data.repository

import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.player.externalSkipIntervals
import com.nuvio.tv.data.remote.api.TheIntroDbApi
import com.nuvio.tv.data.remote.api.TheIntroDbInterval
import com.nuvio.tv.data.remote.api.TheIntroDbMedia
import com.nuvio.tv.ui.screens.player.findActiveSkipInterval
import com.nuvio.tv.ui.screens.player.mergeSkipIntervals
import com.nuvio.tv.ui.screens.player.terminalCreditsTriggerMs
import com.squareup.moshi.Moshi
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.util.concurrent.TimeUnit

class PlaybackSegmentsTest {
    private val movie = SegmentMedia.resolve(true, null, null, "tt0111161")!!
    private val episode = SegmentMedia.resolve(false, 0, 1, "tmdb:123")!!
    private val duration = 1_200_000L
    private val media = TheIntroDbMedia("movie", 42, groupDuration = duration,
        intro = listOf(TheIntroDbInterval(null, 35_123, 0.94, 3)),
        credits = listOf(TheIntroDbInterval(1_000_000, 1_100_000, 0.98, 9),
            TheIntroDbInterval(1_125_000, null, 0.98, 9)))

    @Test fun durationAndCommunityVotesNeedBoundariesFromThisFile() {
        val marks = media.segmentsFor(movie, duration).intervals
        val boundaries = listOf(0L, 35_100L, 1_000_000L, 1_100_000L, 1_125_000L)
        val aligned = marks.map { it.checkEdition(duration, boundaries) }
        assertEquals(3, aligned.count { it.automatic })
        assertEquals(3, externalSkipIntervals(aligned).size)
        val otherCut = marks.map { it.checkEdition(duration, listOf(0L, 39_000L)) }
        assertTrue(otherCut.none { it.automatic })
        assertTrue(externalSkipIntervals(otherCut).isEmpty())
        assertFalse(marks.first().copy(submissions = 2).checkEdition(duration, boundaries).automatic)
        assertFalse(marks.first().copy(confidence = 0.8).checkEdition(duration, boundaries).automatic)
        assertFalse(marks.first().checkEdition(duration + 2000, boundaries).automatic)
        assertTrue(media.segmentsFor(movie, duration + 300_001).intervals.isEmpty())
        assertTrue(media.copy(groupDuration = null).segmentsFor(movie, duration).intervals.isEmpty())
        assertTrue(media.segmentsFor(episode, duration).intervals.isEmpty())
    }

    @Test fun aBroadChapterCannotSwallowTheSceneBetweenSeparateCredits() {
        val marks = media.segmentsFor(movie, duration).intervals
        val broad = SkipInterval(1000.0, 1200.0, "outro", "chapters")
        val merged = mergeSkipIntervals(marks, listOf(broad), true)
        assertEquals(1100.0, findActiveSkipInterval(merged, 1_050_000)!!.endTime, 0.0)
        assertNull(findActiveSkipInterval(merged, 1_110_000))
        assertEquals(1125.0, findActiveSkipInterval(merged, 1_130_000)!!.startTime, 0.0)
        assertEquals(1_125_000L, terminalCreditsTriggerMs(merged, duration))
        assertEquals(duration, terminalCreditsTriggerMs(marks, duration))
    }

    @Test fun explicitNoIntroProtectsOnlyTheMatchingEditionAndCategory() {
        val noIntro = media.copy(intro = listOf(TheIntroDbInterval(null, 0, 0.94, 3)))
        val lower = listOf(SkipInterval(0.0, 40.0, "op", "aniskip"), SkipInterval(42.0, 71.0, "recap", "introdb"))
        val matched = noIntro.segmentsFor(movie, duration).withFallback(lower)
        assertFalse(matched.any { it.type == "op" })
        assertTrue(matched.any { it.type == "recap" })
        assertTrue(noIntro.copy(intro = emptyList()).segmentsFor(movie, duration).withFallback(lower).contains(lower[0]))
        assertTrue(noIntro.segmentsFor(movie, duration + 2_500).withFallback(lower).contains(lower[0]))
    }

    @Test fun mappedAnimeEpisodeKeepsTvdbCoordinateSpaceForReadsAndWrites() = runBlocking {
        val resolver = mockk<SimklIdResolver>()
        val repo = SkipIntroRepository(mockk(), mockk(), mockk(), resolver, mockk(), mockk(), mockk())
        val ids = SimklIdResolver.ResolvedIds(12L, "anime", imdb = "tt0111161", tvdbId = 42)
        coEvery { resolver.resolveEpisodeTvdb("kitsu", "17", 5) } returns (2 to 9)
        coEvery { resolver.resolveIds("kitsu", "17") } returns ids
        val target = requireNotNull(repo.resolveAnimeTarget("kitsu:17:5", 5))
        assertEquals(SegmentMedia(null, null, 42, 2, 9), target)
        val payload = requireNotNull(target.submission(SegmentKind.INTRO, 1000, 9000, duration))
        assertEquals(42, payload.tvdb)
        assertNull(payload.imdb)
        coEvery { resolver.resolveIds("kitsu", "17") } returns ids.copy(tvdbId = null)
        assertNull(repo.resolveAnimeTarget("kitsu:17:5", 5))
    }

    @Test fun submissionUsesOnlyAValidPersonalMeasurement() {
        assertNull(SegmentMedia.resolve(false, null, 1, "tt0111161"))
        assertNull(SegmentMedia.resolve(false, 1, 1, "https://example.test/stream?token=sample"))
        assertNull(movie.submission(SegmentKind.INTRO, 0, 300_001, duration))
        assertNull(movie.submission(SegmentKind.CREDITS, 5000, 4000, duration))
        assertNull(movie.submission(SegmentKind.RECAP, 10, 5009, duration))
        assertNull(movie.submission(SegmentKind.INTRO, 10, 5010, 299_999))
        assertNull(movie.submission(SegmentKind.RECAP, duration - 2000, duration + 10_000, duration))
        assertEquals(5010L, episode.submission(SegmentKind.INTRO, 10, 5010, duration)!!.end)
    }

    @Test fun privateUncachedClientReadsAndWritesAgainstLocalServer() = runBlocking {
        MockWebServer().use { server ->
            val client = NetworkModule.segmentHttpClient()
            assertNull(client.cache)
            assertFalse(client.retryOnConnectionFailure)
            val moshi = Moshi.Builder().build()
            val api = Retrofit.Builder().baseUrl(server.url("/v4/")).client(client)
                .addConverterFactory(MoshiConverterFactory.create(moshi)).build().create(TheIntroDbApi::class.java)
            val repo = SkipIntroRepository(mockk(), mockk(), mockk(), mockk(), mockk(), api, mockk())
            server.enqueue(MockResponse().setBody("""{"tvdb_id":42,"type":"tv","season":0,"episode":1,"group_duration_ms":1200000,"intro":[{"start_ms":null,"end_ms":35001,"confidence":0.95,"submission_count":4}]}"""))
            assertEquals(35.001, repo.primarySegments(episode, duration).intervals.single().endTime, 0.0)
            val read = server.takeRequest(1, TimeUnit.SECONDS)!!
            val url = read.requestUrl!!
            assertEquals("/v4/media", url.encodedPath)
            assertEquals("false", url.queryParameter("merge_unknown"))
            assertEquals("true", url.queryParameter("details"))
            assertEquals("1200000", url.queryParameter("duration_ms"))
            assertNull(read.getHeader("Authorization"))

            val body = episode.submission(SegmentKind.INTRO, 123, 35_123, duration)!!
            server.enqueue(MockResponse().setBody("""{"ok":true,"submissions":[{"id":"test-receipt"}]}"""))
            assertEquals(SubmissionResult.SENT, repo.submit("local-test-key", body))
            val write = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("Bearer local-test-key", write.getHeader("Authorization"))
            assertEquals("no-store", write.getHeader("Cache-Control"))
            assertEquals("POST", write.method)
            assertEquals("/v4/submit", write.path)
            val json = moshi.adapter(Map::class.java).fromJson(write.body.readUtf8())!!
            assertEquals(setOf("type","segment","tmdb_id","season","episode","start_ms","end_ms","video_duration_ms"), json.keys)
            assertEquals(123.0, json["start_ms"])
            assertEquals(35123.0, json["end_ms"])
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            assertEquals(SubmissionResult.UNCERTAIN, repo.submit("local-test-key", body))
            assertEquals(3, server.requestCount)
            server.enqueue(MockResponse().setBody("""{"ok":true,"submissions":[]}"""))
            assertEquals(SubmissionResult.UNCERTAIN, repo.submit("local-test-key", body))
            for ((code, expected) in mapOf(400 to SubmissionResult.REJECTED, 401 to SubmissionResult.KEY_REJECTED,
                403 to SubmissionResult.LOCKED, 422 to SubmissionResult.REJECTED, 429 to SubmissionResult.RATE_LIMIT)) {
                server.enqueue(MockResponse().setResponseCode(code))
                assertEquals(expected, repo.submit("local-test-key", body))
            }
            server.enqueue(MockResponse().setResponseCode(409))
            assertEquals(SubmissionResult.CONFLICT, repo.submit("local-test-key", body))
        }
    }
}
