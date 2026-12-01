package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.mapper.toDomain
import com.nuvio.tv.data.remote.dto.BehaviorHintsDto
import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import com.nuvio.tv.domain.model.Stream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import com.nuvio.tv.core.player.displayedHouseholdSource
import com.nuvio.tv.core.player.householdMedia
import com.nuvio.tv.core.player.householdSource
import com.nuvio.tv.core.player.preferredHouseholdOffers
import com.nuvio.tv.core.player.routeKey
import com.nuvio.tv.core.player.sourceFromRoute
import com.nuvio.tv.core.player.withHouseholdHistory
import com.nuvio.tv.core.sync.HouseholdSources

class HouseholdManualSourceTest {
    private val firstId = "1".repeat(64)
    private val chosenId = "2".repeat(64)
    private val settings = PlayerSettings(streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM)
    private val installed = setOf(HOUSEHOLD_ADDON)

    private fun offer(id: String?, url: String) = Stream(
        name = "Comet · HD", title = null, description = null, url = url, ytId = null,
        infoHash = null, fileIdx = null, externalUrl = null, addonName = HOUSEHOLD_ADDON,
        addonLogo = null, behaviorHints = BehaviorHintsDto(filename = "same.mkv", nuvioSourceId = id).toDomain()
    )

    @Test fun prefersExactFileThenLastPlayedThenTheRealPackWithoutChangingDisplayOrder() {
        val pack = "a".repeat(64)
        val file = "b".repeat(64)
        fun candidate(offerId: String, torrentId: String, fileId: String): Stream {
            val stream = offer(offerId, "https://example.test/temporary")
            return stream.copy(behaviorHints = stream.behaviorHints?.copy(
                nuvioTorrentId = torrentId, nuvioFileId = fileId, nuvioSeasonPack = true
            ))
        }
        val high = candidate("3".repeat(64), "c".repeat(64), "d".repeat(64))
        val otherProvider = candidate(firstId, pack, file)
        val chosen = candidate(chosenId, pack, file)
        val sources = HouseholdSources(chosen.householdSource(true), high.householdSource(), chosen.householdSource(true))
        val display = listOf(high, otherProvider, chosen).withHouseholdHistory(sources)
        assertEquals(listOf(high.name, otherProvider.name, chosen.name), display.map { it.name })
        assertEquals(listOf(chosenId, high.householdManualSourceId(), firstId), display.preferredHouseholdOffers().map { it.householdManualSourceId() })
        assertEquals(true, listOf(otherProvider).withHouseholdHistory(sources).single().householdMark.chosen)
        assertEquals(otherProvider.behaviorHints?.nuvioSourceId,
            listOf(otherProvider).displayedHouseholdSource(sources.chosen)?.offerId)
        assertEquals(high.householdSource()?.label, listOf(otherProvider).withHouseholdHistory(sources).single().householdMark.unavailable)
        val stable = requireNotNull(chosen.householdSource(true))
        assertEquals(stable, sourceFromRoute(stable.routeKey(), "folder/same.mkv")?.copy(at = stable.at))
        assertNull(sourceFromRoute("invalid", "file"))
        assertEquals("tmdb:123", householdMedia("series", "tmdb:123:1:2")?.id)
        assertEquals("tmdb:123", householdMedia("movie", "tmdb:123")?.id)
    }

    @Test fun longReleaseAndLegacyRouteRespectTheProfileContractAndDoNotDisplaceANewerChoice() {
        val old = offer(firstId, "https://example.test/a")
        val verified = old.copy(behaviorHints = old.behaviorHints?.copy(
            nuvioTorrentId = "a".repeat(64), nuvioFileId = "b".repeat(64), filename = "x".repeat(243),
        ))
        val remembered = requireNotNull(verified.householdSource(true))
        assertEquals(160, remembered.label.length)
        val migration = remembered.copy(migrate = true)
        assertEquals(migration, sourceFromRoute(migration.routeKey(), remembered.label)?.copy(at = remembered.at))
        val elsewhere = remembered.copy(torrentId = "d".repeat(64), fileId = "e".repeat(64))
        val absent = listOf(verified).withHouseholdHistory(HouseholdSources(chosen = elsewhere)).single()
        assertEquals(true, absent.householdMark.hasChosen)
        assertEquals(false, absent.householdMark.chosen)
    }

    @Test fun renewedUrlResolvesTheExactManualChoiceAmongSimilarlyNamedFiles() {
        val first = offer(firstId, "https://example.test/first")
        val old = offer(chosenId, "https://example.test/expired")
        val fresh = old.copy(url = "https://example.test/renewed")
        assertEquals(fresh, selectRememberedHouseholdSource(
            listOf(first, fresh), requireNotNull(old.householdManualSourceId()), settings, installed
        ))
        assertNull(selectRememberedHouseholdSource(listOf(first), chosenId, settings, installed))
    }

    @Test fun onlyFreshPlayableOffersFromTheEligibleAddonCanMatch() {
        val fresh = offer(chosenId, "https://example.test/renewed")
        assertNull(selectRememberedHouseholdSource(listOf(fresh.copy(addonName = "Other")), chosenId, settings, installed))
        assertNull(selectRememberedHouseholdSource(listOf(fresh.copy(url = null)), chosenId, settings, installed))
        assertNull(selectRememberedHouseholdSource(listOf(fresh), chosenId, settings, emptySet()))
        assertNull(selectRememberedHouseholdSource(listOf(fresh), chosenId,
            settings.copy(streamAutoPlaySelectedAddons = setOf("Other")), installed))
        assertNull(selectRememberedHouseholdSource(listOf(fresh), chosenId,
            settings.copy(streamAutoPlayMode = StreamAutoPlayMode.REGEX_MATCH, streamAutoPlayRegex = "2160p"), installed))
    }

    @Test fun missingMalformedOrBearerHintsCannotBecomeRememberedChoices() {
        for (invalid in listOf(null, "", "https://example.test/play/token", "f".repeat(63))) {
            assertNull(offer(invalid, "https://example.test/stream").householdManualSourceId())
        }
    }
}
