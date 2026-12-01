package com.nuvio.tv.data.repository

import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import com.nuvio.tv.data.remote.dto.MetaPreviewDto
import com.nuvio.tv.domain.model.ContentType
import org.junit.Assert.*
import org.junit.Test

class HouseholdRelatedPageTest {
    @Test fun nonCatalogIdUsesPublicAliasAndOnlyDeclaredOrigin() {
        val title = relatedTitle("local:opaque", "tt12", ContentType.SERIES, "Test", listOf("Comedy"),
            "Denmark, Sweden, Denmark")!!
        assertEquals("tt12", title.id)
        assertEquals(listOf("Denmark", "Sweden"), title.countries)
        assertNull(relatedTitle("local:opaque", null, ContentType.SERIES, "Test", emptyList(), null))
    }

    @Test fun preservesProviderCardByTypedAliasAndRejectsStalledCursor() {
        val local = MetaPreviewDto(type = "movie", id = "tmdb:17", name = "Movie", imdbId = "tt8",
            poster = "local-art").toDomainOrNull("movie")!!
        val cards = mapOf(("movie" to "tt8") to local)
        val wire = CatalogResponseDto(metas = listOf(
            MetaPreviewDto(type = "movie", id = "tt8", name = "Remote"),
            MetaPreviewDto(type = "series", id = "tt9", name = "New")), nextSkip = 22, hasMore = true, rowRevision = 3)
        val page = wire.relatedPage(cards, 20)!!
        assertEquals(listOf("Movie", "New"), page.items.map { it.name })
        assertEquals("local-art", page.items.first().poster)
        assertEquals(22, page.nextSkip)
        assertNull(wire.copy(nextSkip = 20).relatedPage(cards, 20))
        assertNull(wire.copy(rowRevision = null).relatedPage(cards, 20))
    }
}
