package com.nuvio.tv.ui.screens.ambient

import com.nuvio.tv.data.mapper.toDomain
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.remote.dto.AddonManifestDto
import com.nuvio.tv.data.remote.dto.CatalogDescriptorDto
import org.junit.Assert.assertEquals
import org.junit.Test

class HouseholdAmbientCatalogsTest {
    private val origin = "https://household.invalid"

    private fun addon(id: String, baseUrl: String, vararg rows: String) = AddonManifestDto(
        id = id, name = id, version = "1", catalogs = rows.map { CatalogDescriptorDto("mixed", it, it) }
    ).toDomain(baseUrl)

    @Test fun householdRowsAreUsedInsteadOfTheFirstAddonAndOnlyWithDiscovery() {
        val other = addon("com.other", "https://other.invalid", "christmas")
        val discovery = addon("dk.mkb.nuvio.discovery.p1", "$origin/${"a".repeat(43)}", "for-you", "seasonal")
        val server = addon("server.living-room", ServerCatalog.baseUrl("living-room"), "films")
        val rows = listOf(other, discovery, server).householdAmbientCatalogs(origin)
        assertEquals(listOf("for-you", "seasonal", "films"), rows.map { it.catalog.id })
        assertEquals(emptyList<AmbientCatalog>(), listOf(other, server).householdAmbientCatalogs(origin))
    }
}
