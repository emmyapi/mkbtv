package com.nuvio.tv.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogRowPaginationTest {
    @Test
    fun `mergeCatalogPage advances by returned item count without changing skip step`() {
        val first = row(ids = (0 until 11).map { "a$it" }, skipStep = 50, nextSkip = 11)
        val second = row(ids = (0 until 17).map { "b$it" }, skipStep = 50, nextSkip = 28)

        val merged = first.mergeCatalogPage(second)

        assertEquals(28, merged.items.size)
        assertEquals(50, merged.skipStep)
        assertEquals(28, merged.nextSkip)
        assertEquals(1, merged.currentPage)
        assertEquals(0, merged.consecutiveDuplicatePages)
        assertTrue(merged.hasMore)
    }

    @Test
    fun `mergeCatalogPage advances duplicate pages instead of ending immediately`() {
        val current = row(ids = (0 until 45).map { "m$it" }, skipStep = 50, nextSkip = 45, currentPage = 3)
        val duplicate = row(ids = (27 until 45).map { "m$it" }, skipStep = 50, nextSkip = 63)

        val merged = current.mergeCatalogPage(duplicate)

        assertEquals(45, merged.items.size)
        assertEquals(63, merged.nextSkip)
        assertEquals(1, merged.consecutiveDuplicatePages)
        assertTrue(merged.hasMore)
    }

    @Test
    fun `a page with only unrenderable entries can advance to the next page`() {
        val first = row(listOf("a"), skipStep = 20, nextSkip = 20)
        val skipped = first.mergeCatalogPage(row(emptyList(), skipStep = 20, nextSkip = 40))
        assertTrue(skipped.hasMore)
        assertEquals(40, skipped.nextCatalogSkip())
        assertEquals(listOf("a", "b"), skipped.mergeCatalogPage(
            row(listOf("b"), skipStep = 20, nextSkip = 60)
        ).items.map { it.id })
    }

    @Test
    fun `a recommendation window survives page loads but not a rerank or catalog replacement`() {
        val first = row(listOf("a", "b"), 2, 2).copy(windowRevision = 8, catalogSnapshot = "catalog-A")
        val page = row(listOf("c", "d"), 2, 4).copy(catalogSnapshot = "catalog-A")
        val extended = first.mergeCatalogPage(page)
        assertEquals(first.stableKey(), extended.stableKey())
        assertEquals(first.stableItemKeys(), extended.stableItemKeys().take(2))
        assertFalse(extended.stableKey().replacesHomeWindow(first.stableKey()))
        assertTrue(first.copy(windowRevision = 9).stableKey().replacesHomeWindow(first.stableKey()))
        assertTrue(first.copy(catalogSnapshot = "catalog-B").stableKey().replacesHomeWindow(first.stableKey()))
        assertFalse(first.copy(catalogId = "other", windowRevision = 9).stableKey().replacesHomeWindow(first.stableKey()))
    }

    @Test
    fun `household cursor advances through locally filtered pages until the server reports exhaustion`() {
        var current = row(listOf("a"), 2, 2).copy(windowRevision = 4)
        repeat(5) {
            current = current.mergeCatalogPage(row(emptyList(), 2, current.nextSkip + 2))
            assertTrue(current.hasMore)
        }
        val end = current.mergeCatalogPage(row(listOf("b"), 2, current.nextSkip + 1).copy(hasMore = false))
        assertEquals(listOf("a", "b"), end.items.map { it.id })
        assertFalse(end.hasMore)
    }

    private fun row(
        ids: List<String>,
        skipStep: Int,
        nextSkip: Int,
        currentPage: Int = 0
    ): CatalogRow {
        return CatalogRow(
            addonId = "addon",
            addonName = "Addon",
            addonBaseUrl = "https://example.test",
            catalogId = "catalog",
            catalogName = "Catalog",
            type = ContentType.MOVIE,
            items = ids.map { id ->
                MetaPreview(
                    id = id,
                    type = ContentType.MOVIE,
                    name = id,
                    poster = null,
                    posterShape = PosterShape.POSTER,
                    background = null,
                    logo = null,
                    description = null,
                    releaseInfo = null,
                    imdbRating = null,
                    genres = emptyList()
                )
            },
            hasMore = true,
            currentPage = currentPage,
            supportsSkip = true,
            skipStep = skipStep,
            nextSkip = nextSkip
        )
    }
}
