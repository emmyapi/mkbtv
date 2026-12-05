package com.nuvio.tv.data.repository

import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.player.externalSkipIntervals
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.remote.api.TheIntroDbApi
import com.nuvio.tv.data.remote.api.TheIntroDbInterval
import com.nuvio.tv.data.remote.api.TheIntroDbMedia
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.ui.screens.player.findActiveSkipInterval
import com.nuvio.tv.ui.screens.player.mergeSkipIntervals
import com.nuvio.tv.ui.screens.player.terminalCreditsTriggerMs
import com.squareup.moshi.Moshi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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

    @Test fun anOpeningChapterAndALegacyRecapCannotIntroduceAnEarlySkip() {
        val earlyChapter = SkipInterval(0.0, 40.0, "intro", "chapters")
        val earlyRecap = SkipInterval(0.0, 42.0, "recap", "introdb")
        val intro = media.copy(intro = listOf(TheIntroDbInterval(180_000, 210_000, 0.99, 5)))
            .segmentsFor(movie, duration).intervals.first()
        val chapters = listOf(0L, 40_000L, 180_000L, 210_000L)
        val marks = EditionSegments(listOf(earlyChapter, earlyRecap, intro)).forPlayback(duration, chapters)
        assertNull(findActiveSkipInterval(marks, 1_000))
        assertTrue(findActiveSkipInterval(marks, 185_000)!!.automatic)
        assertTrue(EditionSegments().forPlayback(duration, chapters).isEmpty())
    }

    @Test fun mappedAnimeEpisodeKeepsTvdbCoordinateSpaceForReadsAndWrites() = runBlocking {
        val resolver = mockk<SimklIdResolver>()
        val repo = SkipIntroRepository(resolver, mockk(), mockk())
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

    @Test fun publicMediaLookupSendsNoCredentials() = runBlocking {
        MockWebServer().use { server ->
            val client = NetworkModule.segmentHttpClient()
            assertNull(client.cache)
            assertFalse(client.retryOnConnectionFailure)
            val moshi = Moshi.Builder().build()
            val api = Retrofit.Builder().baseUrl(server.url("/v4/")).client(client)
                .addConverterFactory(MoshiConverterFactory.create(moshi)).build().create(TheIntroDbApi::class.java)
            val repo = SkipIntroRepository(mockk(), api, mockk())
            server.enqueue(MockResponse().setBody("""{"tvdb_id":42,"type":"tv","season":0,"episode":1,"group_duration_ms":1200000,"intro":[{"start_ms":null,"end_ms":35001,"confidence":0.95,"submission_count":4}]}"""))
            assertEquals(35.001, repo.primarySegments(episode, duration).intervals.single().endTime, 0.0)
            val read = server.takeRequest(1, TimeUnit.SECONDS)!!
            val url = read.requestUrl!!
            assertEquals("/v4/media", url.encodedPath)
            assertEquals("false", url.queryParameter("merge_unknown"))
            assertEquals("true", url.queryParameter("details"))
            assertEquals("1200000", url.queryParameter("duration_ms"))
            assertNull(read.getHeader("Authorization"))
        }
    }

    private fun discovery(origin: String, base: String, addonId: String): DiscoverSearchApi {
        val profiles = mockk<ProfileManager> {
            every { activeProfileId } returns MutableStateFlow(2)
            every { activeProfileReady } returns MutableStateFlow(true)
        }
        val installed = mockk<Addon> {
            every { id } returns addonId
            every { baseUrl } returns base
            every { enabled } returns false
        }
        val addons = mockk<AddonRepository> {
            every { getInstalledAddons() } returns flowOf(listOf(installed))
        }
        return DiscoverSearchApi(profiles, addons, Moshi.Builder().build(), origin)
    }

    private val measurement = requireNotNull(episode.submission(SegmentKind.INTRO, 84_512, 96_876, duration))

    @Test fun activeProfileSubmitsOnceThroughTheHouseholdAndRequiresAReceipt() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString()
            val token = "A".repeat(43)
            val api = discovery(origin, origin + token, "dk.mkb.nuvio.discovery.p2")
            val repo = SkipIntroRepository(mockk(), mockk(), api)
            server.enqueue(MockResponse().setBody("""{"ok":true,"submissions":[{"id":"test-receipt"}]}"""))
            assertEquals(SegmentStatus.SENT, repo.submit(2, measurement))
            val write = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertNull(write.getHeader("Authorization"))
            assertEquals("no-store", write.getHeader("Cache-Control"))
            assertEquals("POST", write.method)
            assertEquals("/$token/segment-submit.json", write.path)
            val json = Moshi.Builder().build().adapter(Map::class.java).fromJson(write.body.readUtf8())!!
            assertEquals(setOf("type","segment","tmdb_id","season","episode","start_ms","end_ms","video_duration_ms"), json.keys)
            assertEquals(84_512.0, json["start_ms"])
            assertEquals(96_876.0, json["end_ms"])

            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            // A replay would consume this receipt and would incorrectly be reported as a successful submission.
            server.enqueue(MockResponse().setBody("""{"ok":true,"submissions":[{"id":"explicit-retry"}]}"""))
            assertEquals(SegmentStatus.UNCERTAIN, repo.submit(2, measurement))
            assertEquals(2, server.requestCount)
            assertEquals(SegmentStatus.SENT, repo.submit(2, measurement))

            // A second marking replaces the local marker and is sent once as a correction.
            server.enqueue(MockResponse().setBody(
                """{"ok":true,"submissions":[{"id":"correction"}],"local_saved":true,"local_updated":true,"api_status":"sent"}"""))
            assertEquals(SegmentSubmitResult(SegmentStatus.LOCAL_UPDATED, localSaved = true),
                repo.submit(2, measurement, confirmRetry = false))
            server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"rate_limited","local_saved":true}"""))
            assertEquals(SegmentSubmitResult(SegmentStatus.RATE_LIMIT, localSaved = true),
                repo.submit(2, measurement, confirmRetry = false))

            server.enqueue(MockResponse().setBody("""{"ok":true,"submissions":[]}"""))
            assertEquals(SegmentStatus.UNCERTAIN, repo.submit(2, measurement))
            for (reason in listOf("household_key_unavailable", "catalog_unavailable")) {
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"$reason"}"""))
                assertEquals(SegmentStatus.UNAVAILABLE, repo.submit(2, measurement))
            }
            for ((code, expected) in mapOf(400 to SegmentStatus.REJECTED, 401 to SegmentStatus.UNAVAILABLE,
                403 to SegmentStatus.LOCKED, 404 to SegmentStatus.UNAVAILABLE, 409 to SegmentStatus.CONFLICT,
                422 to SegmentStatus.REJECTED, 429 to SegmentStatus.RATE_LIMIT, 502 to SegmentStatus.UNCERTAIN)) {
                server.enqueue(MockResponse().setResponseCode(code))
                assertEquals(expected, repo.submit(2, measurement))
            }
        }
    }

    @Test fun profileMismatchUntrustedOriginsAndRedirectsCannotForwardAMeasurement() = runTest {
        MockWebServer().use { server ->
            MockWebServer().use { other ->
                val origin = server.url("/").toString()
                val token = "A".repeat(43)
                val addonId = "dk.mkb.nuvio.discovery.p2"
                val base = origin + token
                val api = discovery(origin, base, addonId)
                assertEquals(SegmentStatus.UNAVAILABLE, api.submitSegment(1, measurement))
                val wrongId = discovery(origin, base, "dk.mkb.nuvio.discovery.p3")
                assertEquals(SegmentStatus.UNAVAILABLE, wrongId.submitSegment(2, measurement))
                val wrongOrigin = discovery(origin, other.url("/$token").toString(), addonId)
                assertEquals(SegmentStatus.UNAVAILABLE, wrongOrigin.submitSegment(2, measurement))
                assertEquals(0, server.requestCount)
                assertEquals(0, other.requestCount)

                val restored = discovery(origin, base, base)
                server.enqueue(MockResponse().setBody("""{"id":"dk.mkb.nuvio.discovery.p1","name":"Discovery","version":"1"}"""))
                assertEquals(SegmentStatus.UNAVAILABLE, restored.submitSegment(2, measurement))
                val manifest = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("GET", manifest.method)
                assertEquals("/$token/manifest.json", manifest.path)
                assertEquals(1, server.requestCount)

                server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/elsewhere")))
                other.enqueue(MockResponse().setBody("""{"ok":true,"submissions":[{"id":"untrusted"}]}"""))
                assertEquals(SegmentStatus.UNCERTAIN, api.submitSegment(2, measurement))
                assertEquals(2, server.requestCount)
                assertEquals(0, other.requestCount)
            }
        }
    }

    @Test
    fun `local marker replaces every external interval of its category and keeps other categories`() {
        val local = listOf(
            SkipInterval(61.0, 95.5, "intro", "mkbtv-local", automatic = true),
            SkipInterval(2500.0, 2600.0, "outro", "mkbtv-local", automatic = true)
        )
        val external = listOf(
            SkipInterval(58.0, 90.0, "intro", "theintrodb"),
            SkipInterval(60.0, 92.0, "op", "theintrodb"),
            SkipInterval(0.0, 40.0, "recap", "theintrodb"),
            SkipInterval(2490.0, 2610.0, "credits", "theintrodb"),
            SkipInterval(2610.0, 2640.0, "post-credits", "theintrodb")
        )

        val merged = mergeSegmentSources(local, external)

        assertEquals(local + listOf(external[2], external[4]), merged)
    }
}
