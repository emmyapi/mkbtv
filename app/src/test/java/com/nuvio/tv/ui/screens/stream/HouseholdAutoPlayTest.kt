package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import com.nuvio.tv.ui.screens.player.forNextEpisodeAutoPlay
import com.nuvio.tv.ui.screens.player.shouldResetEpisodePickerRows
import com.nuvio.tv.ui.screens.player.withEpisodePickerResults
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HouseholdAutoPlayTest {
    private val base = "http://10.0.0.2:4301/test".toHttpUrl()
    private val settings = PlayerSettings(streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM)
    private val addons = setOf(HOUSEHOLD_ADDON)
    private val guard = Addon(
        id = "local.mkb.torboxhome", name = HOUSEHOLD_ADDON, version = "1", description = null,
        logo = null, baseUrl = base.toString(), catalogs = emptyList(), types = emptyList(), resources = emptyList()
    )

    private fun offer(n: Int, group: String? = null, name: String = "1080p"): Stream {
        val id = n.toString(16).padStart(64, '0')
        return Stream(
            name, null, null, "$base/play/sample.$id", null, null, null, null,
            StreamBehaviorHints(null, group, null, null, filename = "$n.mkv", videoSize = 1024, nuvioSourceId = id),
            HOUSEHOLD_ADDON, null
        )
    }

    @Test fun onlyTheRegisteredPrivateGuardAndSignedPathCanBeProbed() {
        val valid = offer(1)
        val url = requireNotNull(valid.url)
        assertNotNull(HouseholdAutoPlay.guardEndpoint(base, valid))
        for (invalid in listOf(
            url.replace("/test/", "/other/"), url.replace("4301", "4302"), url.replace("http:", "https:"),
            url.replace("10.0.0.2", "10.0.0.3"), url.replace("/play/", "/stream/"),
            url.replace("/sample.", "/bad/path."), "$url?extra=1", "$url#part", url.replace("http://", "http://user@")
        )) assertNull(HouseholdAutoPlay.guardEndpoint(base, valid.copy(url = invalid)))
        for (host in listOf("example.test", "10.0.0.2.example.test", "8.8.8.8", "127.0.0.1", "169.254.1.1")) {
            val wrongBase = base.newBuilder().host(host).build()
            assertNull(HouseholdAutoPlay.guardEndpoint(wrongBase, valid.copy(url = url.replace(base.host, host))))
        }
        assertNull(HouseholdAutoPlay.guardEndpoint(base, valid.copy(addonName = "Other")))
        assertNull(HouseholdAutoPlay.guardEndpoint(base, valid.copy(behaviorHints = null)))
    }

    @Test fun exactPickThenEligiblePreferredGroupThenRankedOffersWithoutDuplicateFiles() = runBlocking {
        val exact = offer(3)
        val duplicate = offer(4).copy(behaviorHints = exact.behaviorHints!!.copy(nuvioSourceId = "4".repeat(64)))
        val excluded = offer(1, group = "same", name = "720p")
        val preferred = offer(2, group = "same")
        val firstRanked = offer(5)
        val seen = mutableListOf<String>()
        val result = HouseholdAutoPlay.verify(exact, listOf(duplicate, firstRanked, excluded, preferred, exact), base,
            settings.copy(streamAutoPlayMode = StreamAutoPlayMode.REGEX_MATCH, streamAutoPlayRegex = "1080p"),
            addons, "same") {
            seen += it.toString()
            listOf(409, 503, 302)[seen.lastIndex]
        }
        assertEquals(firstRanked, result)
        assertEquals(listOf(exact.url, preferred.url, firstRanked.url), seen)
    }

    @Test fun rejectedCandidatesAreBoundedAndUnexpectedResponsesStopImmediately() = runBlocking {
        val offers = (1..8).map { offer(it) }
        for ((status, expectedCount) in listOf(410 to 4, 503 to 4, 401 to 1, 403 to 1, 200 to 1, null to 1)) {
            var attempts = 0
            assertNull(HouseholdAutoPlay.verify(offers.first(), offers, base, settings, addons, null) {
                attempts++
                status
            })
            assertEquals(expectedCount, attempts)
        }
        var attempts = 0
        assertNull(HouseholdAutoPlay.verify(offers.first(), offers, base,
            settings.copy(streamAutoPlayMode = StreamAutoPlayMode.MANUAL), addons, null) {
            attempts++
            409
        })
        assertEquals(1, attempts)
    }

    @Test fun slowFirstCandidateFallsBackToNextEligibleBingeGroupOffer() = runTest {
        val ranked = offer(1)
        val slow = offer(2, "group")
        val working = offer(3, "group")
        val seen = mutableListOf<String>()
        val result = HouseholdAutoPlay.forPlayback(slow, listOf(ranked, slow, working), listOf(guard), settings, "group") {
            seen += it.toString()
            if (seen.size == 1) throw SocketTimeoutException()
            302
        }
        assertEquals(working, result)
        assertEquals(listOf(slow.url, working.url), seen)
    }

    @Test fun allSlowCandidatesShareOneDeadline() = runTest {
        val offers = (1..5).map { offer(it) }
        var attempts = 0
        val result = HouseholdAutoPlay.forPlayback(offers.first(), offers, listOf(guard), settings, null) {
            attempts++
            delay(20_000)
            throw SocketTimeoutException()
        }
        assertNull(result)
        assertEquals(3, attempts)
    }

    @Test fun freshEpisodePickerResultsReplaceSameEpisodeCacheAndSurviveLookupErrors() = runTest {
        fun groups(vararg streams: Stream) = listOf(AddonStreams(HOUSEHOLD_ADDON, null, streams.toList()))
        val stale = NetworkResult.Success(groups(offer(1)))
        val fresh = groups(offer(2))
        val complete = NetworkResult.Success(groups(offer(2), offer(3)))
        val failed = NetworkResult.Error("earlier lookup")
        val search = flowOf(NetworkResult.Loading, failed, NetworkResult.Success(emptyList<AddonStreams>()), complete)
        for (oldPicker in listOf(stale, failed)) {
            val rendered = if (shouldResetEpisodePickerRows(requestChanged = false, forceRefresh = false, freshGroups = fresh)) {
                search.withEpisodePickerResults(fresh).toList()
            } else listOf(oldPicker)
            assertEquals(listOf(NetworkResult.Success(fresh), complete), rendered)
        }
        assertEquals(false, shouldResetEpisodePickerRows(requestChanged = false, forceRefresh = false, freshGroups = null))
        assertEquals(search.toList(), search.withEpisodePickerResults(null).toList())
    }

    @Test fun manualNextEpisodeVerifiesRememberedAndRankedOffersUsingItsEffectiveSourceSettings() = runTest {
        val saved = settings.copy(
            streamAutoPlayMode = StreamAutoPlayMode.MANUAL,
            streamAutoPlayNextEpisodeEnabled = true,
            streamAutoPlayNextEpisodeFallbackEnabled = true,
            streamAutoPlaySource = StreamAutoPlaySource.ENABLED_PLUGINS_ONLY,
            streamAutoPlaySelectedAddons = setOf("Other"),
            streamAutoPlaySelectedPlugins = setOf("Plugin"),
            streamAutoPlayRegex = "no match"
        )
        val ranked = offer(1)
        val remembered = offer(2)
        val seen = mutableListOf<String>()
        val effective = requireNotNull(saved.forNextEpisodeAutoPlay())
        val result = HouseholdAutoPlay.forEpisodePlayback(
            ranked, listOf(ranked, remembered), listOf(guard), effective, null, remembered.householdManualSourceId()
        ) {
            seen += it.toString()
            if (seen.size == 1) 409 else 302
        }
        assertEquals(ranked, result)
        assertEquals(listOf(remembered.url, ranked.url), seen)
    }

    @Test fun groupOnlyNextEpisodeLimitsRememberedFilenameAndFallbackCandidatesToCurrentGroup() = runTest {
        val same = offer(1, "current")
        val alternate = offer(2, "current")
        val wrongFilenamePick = offer(3, "other")
        val wrongRemembered = offer(4, "other")
        val offers = listOf(wrongRemembered, same, alternate)
        val effective = requireNotNull(settings.copy(
            streamAutoPlayMode = StreamAutoPlayMode.MANUAL,
            streamAutoPlayNextEpisodeEnabled = true,
            streamAutoPlayNextEpisodeFallbackEnabled = false,
            streamAutoPlayPreferBingeGroupForNextEpisode = true,
            streamAutoPlaySelectedAddons = setOf("Other")
        ).forNextEpisodeAutoPlay())
        val seen = mutableListOf<String>()
        val result = HouseholdAutoPlay.forEpisodePlayback(
            wrongFilenamePick, offers, listOf(guard), effective, "current", wrongRemembered.householdManualSourceId()
        ) {
            seen += it.toString()
            if (seen.size == 1) 410 else 302
        }
        assertEquals(alternate, result)
        assertEquals(listOf(same.url, alternate.url), seen)
        for (missingGroup in listOf(null, "unavailable")) {
            assertNull(HouseholdAutoPlay.forEpisodePlayback(
                wrongFilenamePick, offers, listOf(guard), effective, missingGroup, wrongRemembered.householdManualSourceId()
            ) { error("No candidate should be probed") })
        }
    }

    @Test fun otherSourcesPassThroughAndHouseholdRequiresOneEnabledRegisteredGuard() = runTest {
        val household = offer(1)
        val other = household.copy(addonName = "Other")
        val offers = listOf(other, household)
        val noProbe: suspend (HttpUrl) -> Int? = { error("unexpected probe") }
        assertEquals(other, HouseholdAutoPlay.forPlayback(other, offers, emptyList(), settings, null, noProbe))
        for (invalid in listOf(listOf(guard.copy(enabled = false)), listOf(guard.copy(id = "other")), listOf(guard, guard))) {
            assertNull(HouseholdAutoPlay.forPlayback(household, offers, invalid, settings, null, noProbe))
        }
    }

    @Test fun headDoesNotFollowTheMediaRedirect() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/media")))
            server.enqueue(MockResponse().setBody("media"))
            assertEquals(302, HouseholdAutoPlay.head(server.url("/signed")))
            assertEquals("HEAD", server.takeRequest(1, TimeUnit.SECONDS)?.method)
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun redirectWithoutValidLocationStopsVerification() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(302))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "invalid address"))
            assertNull(HouseholdAutoPlay.head(server.url("/first")))
            assertNull(HouseholdAutoPlay.head(server.url("/second")))
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun guardThatAcceptsHeadButTimesOutAllowsTheNextOffer() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/media")))
            val offers = listOf(offer(1), offer(2))
            val result = HouseholdAutoPlay.forPlayback(offers.first(), offers, listOf(guard), settings, null) { endpoint ->
                HouseholdAutoPlay.head(server.url(endpoint.encodedPath), timeoutMs = 1_000)
            }
            assertEquals(offers.last(), result)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
