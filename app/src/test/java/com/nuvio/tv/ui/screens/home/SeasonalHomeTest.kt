package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.data.mapper.toDomain
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.remote.dto.AddonManifestDto
import com.nuvio.tv.data.remote.dto.CatalogDescriptorDto
import com.nuvio.tv.data.repository.SeasonalHistory
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.catalogsForHomeSettings
import com.nuvio.tv.domain.model.mergeCatalogPage
import com.nuvio.tv.domain.model.legacyKey
import com.nuvio.tv.domain.model.seasonalHomeOrder
import com.nuvio.tv.domain.model.stableItemKeys
import com.nuvio.tv.domain.model.stableKey
import com.nuvio.tv.ui.screens.addon.collectionMoveTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeasonalHomeTest {
    private val addon = AddonManifestDto(id = "dk.mkb.nuvio.discovery.p3", name = "Discovery", version = "1",
        catalogs = listOf(CatalogDescriptorDto("mixed", "seasonal", "Christmas")),
        seasonalOccurrence = "2027-christmas", seasonalValidUntil = 27_000L, configVersion = 1L
    ).toDomain("https://household.invalid/private")

    private fun card(id: String, type: ContentType = ContentType.MOVIE) =
        MetaPreview(id = id, name = id, type = type, poster = null, posterShape = PosterShape.POSTER,
            background = null, logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList())

    private val row = CatalogRow(addon.id, addon.name, addon.baseUrl, "seasonal", "Christmas",
        ContentType.UNKNOWN, "mixed", listOf(card("tt1"), card("tt2"), card("tt3", ContentType.SERIES)),
        seasonalOccurrence = addon.seasonalOccurrence, seasonalValidUntil = addon.seasonalValidUntil,
        rowRevision = addon.configVersion)
    private val history = SeasonalHistory(3, addon.baseUrl, emptyMap(), emptySet())

    @Test fun visibleCardsRespectLocalWatchesRewatchesAndStartedSeries() {
        val rewatch = row.copy(items = listOf(row.items.first().copy(
            seasonalRewatchAt = 10L, seasonalTmdbId = "tmdb:1")) + row.items.drop(1))
        val played = history.copy(watched = mapOf("tmdb:1" to 10L, "tt2" to 5L), startedSeries = setOf("tt3"))
        assertEquals(listOf("tt1"), rewatch.excludeSeasonalHistory(played)!!.items.map { it.id })
        assertTrue(rewatch.excludeSeasonalHistory(played.copy(watched = played.watched + ("tmdb:1" to 11L)))!!.items.isEmpty())
        assertEquals(rewatch, rewatch.excludeSeasonalHistory(history))
        assertNull(rewatch.excludeSeasonalHistory(null))
        assertNull(rewatch.excludeSeasonalHistory(history.copy(profileId = 2)))
    }

    @Test fun removalOrRefillWaitsForFocusReleaseButCalendarExpiryWinsImmediately() {
        val refill = row.copy(items = listOf(card("tt4")))
        assertEquals(row, seasonalSnapshotForDisplay(refill, addon, 3, 25_000L, history, row))
        assertEquals(refill, seasonalSnapshotForDisplay(refill, addon, 3, 25_000L, history, null))
        val page = row.copy(items = row.items + card("tt4"), currentPage = 1, nextSkip = 4, hasMore = false)
        val watched = history.copy(watched = mapOf("tt1" to 10L))
        assertEquals(page, seasonalSnapshotForDisplay(page, addon, 3, 25_000L, watched, row))
        assertEquals(row.copy(hasMore = false), seasonalSnapshotForDisplay(page.copy(rowRevision = 2), addon, 3, 25_000L, watched, row))
        // Cold start: the old first page is focused when skip=16 returns from a newer publication.
        val first = row.copy(items = (1..16).map { card("tt$it") }, supportsSkip = true, skipStep = 16, nextSkip = 16)
        val published = addon.copy(configVersion = 2)
        val fresh = first.copy(rowRevision = 2)
        val second = fresh.copy(items = (17..32).map { card("tt$it") }, nextSkip = 32)
        assertFalse(first.acceptsSeasonalPage(second, addon, 3, 25_000L))
        val adopted = seasonalSnapshotForDisplay(fresh, published, 3, 25_000L, history, first)!!
        assertEquals(fresh, adopted)
        assertEquals(16, adopted.nextSkip)
        assertTrue(adopted.hasMore)
        assertFalse(adopted.acceptsSeasonalPage(second.copy(rowRevision = 1), published, 3, 25_000L))
        assertFalse(adopted.acceptsSeasonalPage(second, published, 4, 25_000L))
        assertFalse(adopted.acceptsSeasonalPage(second.copy(seasonalOccurrence = "new-year"), published, 3, 25_000L))
        assertTrue(adopted.acceptsSeasonalPage(second, published, 3, 25_000L))
        val loaded = adopted.mergeCatalogPage(second)
        assertEquals((1..32).map { "tt$it" }, seasonalSnapshotForDisplay(loaded, published, 3, 25_000L,
            history, adopted)!!.items.map { it.id })
        // A reordered replacement keeps its full window separate until the explicit edge press.
        val reordered = fresh.copy(items = first.items.dropLast(1).reversed() + card("tt40"))
        val held = seasonalSnapshotForDisplay(reordered, published, 3, 25_000L, history, first)!!
        assertEquals(first.copy(pendingSeasonalRevision = 2), held)
        val later = reordered.mergeCatalogPage(second)
        assertEquals(held, seasonalSnapshotForDisplay(later, published, 3, 25_000L, history, held))
        val switched = seasonalSnapshotForDisplay(later, published, 3, 25_000L, history, null)!!
        assertEquals(later, switched)
        assertEquals("tt15", switched.items[nearestSeasonalAnchor(first.stableItemKeys(), switched.stableItemKeys(), 15)].id)
        val exhausted = addon.copy(catalogs = emptyList())
        assertEquals(row, seasonalSnapshotForDisplay(refill, exhausted, 3, 25_000L, history, row))
        assertNull(seasonalSnapshotForDisplay(refill, exhausted, 3, 25_000L, history, null))
        assertNull(seasonalSnapshotForDisplay(refill, addon, 3, 27_000L, history, row))
        assertNull(seasonalSnapshotForDisplay(refill, addon, 4, 25_000L, history, row))
        assertNull(seasonalSnapshotForDisplay(refill, addon.copy(baseUrl = "other"), 3, 25_000L, history, row))
        assertNull(seasonalSnapshotForDisplay(refill, addon.copy(seasonalOccurrence = "new-year"), 3, 25_000L, history, row))
    }

    @Test fun homeDetailReturnFindsThePagedPosterAfterRefillAndRejectsOtherProfilesAndOccurrences() {
        val paged = row.copy(items = (1..32).map { card("tt$it") }, supportsSkip = true, currentPage = 1)
        val target = HomeCatalogReturn(paged.stableKey(), paged.stableItemKeys()[18], paged.seasonalOccurrence, paged.currentPage)
        val firstPage = paged.copy(items = paged.items.take(16), currentPage = 0)
        assertEquals(-1, target.itemIndex(firstPage))
        assertTrue(target.needsNextPage(firstPage))
        assertEquals(18, target.itemIndex(paged))
        assertEquals(17, target.itemIndex(paged.copy(items = paged.items.drop(1))))
        assertFalse(target.needsNextPage(paged))
        assertFalse(target.needsNextPage(firstPage.copy(hasMore = false)))
        for (other in listOf(paged.copy(addonId = "dk.mkb.nuvio.discovery.p2"),
            paged.copy(addonBaseUrl = "other"), paged.copy(seasonalOccurrence = "new-year"))) {
            assertEquals(-1, target.itemIndex(other))
            assertFalse(target.needsNextPage(other.copy(currentPage = 0)))
        }
    }

    @Test fun seasonalPositionFollowsTheSavedHomeOrderWhenNewRowsAppear() {
        val key = row.legacyKey()
        val incoming = listOf("movies", key, "custom-list", "collection_new")
        val bottom = listOf("movies", "custom-list", "collection_new", key)
        for (saved in listOf(emptyList(), listOf("movies"), listOf("movies", key))) {
            assertEquals(bottom, seasonalHomeOrder(incoming, saved))
        }
        for (saved in listOf(listOf(key, "movies"), listOf("movies", key, "custom-list"))) {
            assertEquals(saved + "collection_new", seasonalHomeOrder(saved + "collection_new", saved))
        }
        assertEquals(listOf("movies"), seasonalHomeOrder(listOf("movies"), listOf(key)))
    }

    @Test fun stableIdentitySupportsSettingsDuringCalendarGaps() {
        assertEquals(row.stableKey(), row.copy(catalogName = "New Year").stableKey())
        val gap = addon.copy(catalogs = emptyList(), seasonalOccurrence = null)
        assertTrue(gap.catalogs.isEmpty())
        assertEquals("seasonal", gap.catalogsForHomeSettings().single().id)
        assertTrue(gap.copy(seasonalValidUntil = null).catalogsForHomeSettings().isEmpty())
    }

    @Test fun homeHidesRowsFromOtherAddonsOnlyWhenDiscoveryIsInstalled() {
        val origin = "https://household.invalid"
        val discovery = addon.copy(baseUrl = "$origin/${"a".repeat(43)}")
        val other = addon.copy(id = "com.other", baseUrl = "https://other.invalid")
        val server = ServerCatalog.baseUrl("living-room")
        val installed = listOf(discovery, other)
        assertTrue(isForeignHomeRow(other.baseUrl, installed, origin))
        assertFalse(isForeignHomeRow(discovery.baseUrl, installed, origin))
        assertFalse(isForeignHomeRow(server, installed, origin))
        assertFalse(isForeignHomeRow(other.baseUrl, listOf(other), origin))
    }

    @Test fun followAddonOrderMovesCollectionsAcrossOrdinaryAddonBlocksOnly() {
        val key = row.legacyKey()
        val bottom = listOf("movies", "collection_favorites", key)
        assertNull(collectionMoveTarget(bottom, 1, 1) { "Discovery" })
        assertEquals(0, collectionMoveTarget(bottom, 1, -1) { "Discovery" })
        val top = listOf("collection_favorites", "movies", "series", key)
        assertEquals(2, collectionMoveTarget(top, 0, 1) { "Discovery" })
        assertNull(collectionMoveTarget(top, 0, -1) { "Discovery" })
    }
}
