package com.nuvio.tv.ui.components

import android.content.res.Configuration
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.screens.home.HeroCarouselRow
import com.nuvio.tv.ui.screens.home.HomeRow
import com.nuvio.tv.ui.screens.home.HomeScreenFocusState
import com.nuvio.tv.ui.screens.home.HomeUiState
import com.nuvio.tv.ui.screens.home.ModernHomeContent
import com.nuvio.tv.ui.screens.home.ModernHomePresentationState
import com.nuvio.tv.ui.screens.home.buildCarouselRowLookups
import com.nuvio.tv.ui.screens.home.buildCatalogItem
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.asStable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PosterRowExpansionTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var listState: LazyListState
    private var focusedIndex = -1

    @Test
    fun rapidDpadRetargetAndReversalKeepBystandersStillOnEveryFrame() {
        val folded = setUpRow(List(5) { PosterShape.POSTER })
        press(Key.DirectionDown, 0)
        press(Key.DirectionRight, 1)
        compose.mainClock.advanceTimeBy(2_000)
        val opened = geometry()
        val extra = opened[1].width - folded[1].width
        assertTrue("The focused poster opened", extra > 0)

        fun checkTransferFrame(): List<CardBounds> {
            val current = geometry()
            assertEquals("Extra width across the row", extra, current.sumOf { it.width } - folded.sumOf { it.width })
            assertEquals("Poster before the transfer", opened.first(), current.first())
            assertEquals("Poster after the transfer", opened.last(), current.last())
            return current
        }
        fun advanceFrames(count: Int, receiver: Int) {
            var previous = geometry()
            repeat(count) {
                compose.mainClock.advanceTimeByFrame()
                val current = checkTransferFrame()
                for (index in current.indices) {
                    val change = current[index].width - previous[index].width
                    assertTrue("Poster $index reversed by $change pixels during handoff to $receiver",
                        if (index == receiver) change >= 0 else change <= 0)
                }
                previous = current
            }
        }

        press(Key.DirectionRight, 2)
        checkTransferFrame()
        advanceFrames(4, receiver = 2)
        val midway = geometry()
        assertTrue("Both neighboring posters share the opening", midway[1].width > folded[1].width &&
            midway[2].width > folded[2].width)

        press(Key.DirectionRight, 3)
        checkTransferFrame()
        advanceFrames(4, receiver = 3)
        assertTrue("The new receiver starts before the configured dwell", geometry()[3].width > folded[3].width)

        press(Key.DirectionLeft, 2)
        checkTransferFrame()
        advanceFrames(40, receiver = 2)
        val settled = geometry()
        assertEquals(folded[1].width, settled[1].width)
        assertEquals(folded[2].width + extra, settled[2].width)
        assertEquals(folded[3].width, settled[3].width)
    }

    @Test
    fun landscapeNeedsNoExtraWidthAndReturningToTheRowWaitsForFocusAgain() {
        val folded = setUpRow(listOf(PosterShape.POSTER, PosterShape.LANDSCAPE, PosterShape.POSTER))
        press(Key.DirectionDown, 0)
        compose.mainClock.advanceTimeBy(2_000)
        val openWidth = geometry().first().width
        assertTrue(openWidth > folded.first().width)

        press(Key.DirectionRight, 1)
        var previousWidth = openWidth
        var sawPartialWidth = false
        repeat(40) {
            compose.mainClock.advanceTimeByFrame()
            val current = geometry()
            val shrinking = current.first().width
            assertTrue("Shrinking toward the landscape neighbor", shrinking in folded.first().width..previousWidth)
            assertEquals("Native landscape width", folded[1].width, current[1].width)
            if (shrinking > folded.first().width && shrinking < openWidth) sawPartialWidth = true
            previousWidth = shrinking
        }
        assertTrue("An intermediate width was measured", sawPartialWidth)
        assertEquals(folded, geometry())

        press(Key.DirectionRight, 2)
        compose.mainClock.advanceTimeBy(500)
        assertEquals("The open row hands off to its last poster without another dwell", openWidth, geometry().last().width)
        press(Key.DirectionUp)
        compose.onNodeWithTag("outside").assertIsFocused()
        compose.mainClock.advanceTimeBy(500)
        assertEquals("Leaving the row closes it", folded, geometry())

        press(Key.DirectionDown, 2)
        compose.mainClock.advanceTimeBy(350)
        assertEquals("Returning starts a fresh dwell", folded, geometry())
        press(Key.DirectionUp)
        compose.onNodeWithTag("outside").assertIsFocused()
        compose.mainClock.advanceTimeBy(1_500)
        assertEquals("An abandoned dwell cannot reopen the row", folded, geometry())
        press(Key.DirectionDown, 2)
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals(openWidth, geometry().last().width)
    }

    @Test
    fun partiallyVisibleNeighborScrollsOnlyAsFarAsItsTrailingEdge() {
        setUpRow(List(5) { PosterShape.POSTER }, viewportWidth = 350.dp)
        press(Key.DirectionDown, 0)
        compose.mainClock.advanceTimeBy(2_000)
        val openedWidth = geometry().first().width
        val overflow = compose.runOnIdle {
            val info = listState.layoutInfo
            val neighbor = info.visibleItemsInfo.single { it.index == 1 }
            neighbor.offset + neighbor.size - info.viewportEndOffset
        }
        assertTrue("Expected a clipped neighbor, measured overflow $overflow", overflow > 0)
        val initialRight = geometry()[1].let { it.left + it.width }

        press(Key.DirectionRight, 1)
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle {
            val info = listState.layoutInfo
            val neighbor = info.visibleItemsInfo.single { it.index == 1 }
            assertEquals(openedWidth, neighbor.size)
            assertTrue("The full focused card is visible", neighbor.offset >= info.viewportStartOffset &&
                neighbor.offset + neighbor.size <= info.viewportEndOffset)
            assertEquals("The row scrolls by the clipped pixels alone", overflow, initialRight - neighbor.offset - neighbor.size)
        }
    }

    @Test
    fun aFullyVisiblePosterStaysInViewAsItGrowsPastTheEdge() {
        setUpRow(listOf(PosterShape.LANDSCAPE, PosterShape.POSTER, PosterShape.POSTER), viewportWidth = 300.dp)
        press(Key.DirectionDown, 0)
        compose.mainClock.advanceTimeBy(2_000)
        compose.runOnIdle {
            val layout = listState.layoutInfo
            val neighbor = layout.visibleItemsInfo.single { it.index == 1 }
            assertTrue("The compact neighbor fits", neighbor.offset + neighbor.size <= layout.viewportEndOffset)
        }
        val folded = geometry()[1]
        press(Key.DirectionRight, 1)
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle {
            val layout = listState.layoutInfo
            val expanded = layout.visibleItemsInfo.single { it.index == 1 }
            assertTrue(expanded.size > folded.width)
            assertEquals("Only the added width past the visible edge is scrolled",
                layout.viewportEndOffset, expanded.offset + expanded.size)
        }
    }

    @Test
    fun modernHomeWaitsForItsFirstDwellThenSlidesOnDpadAndReversesBeforeTheNextDwell() {
        val catalog = catalog(List(4) { PosterShape.POSTER })
        val row = HeroCarouselRow(
            key = "films", title = "Films", globalRowIndex = 0,
            items = catalog.items.map { buildCatalogItem(it, catalog, false, it.id) }.asStable()
        )
        val presentation = ModernHomePresentationState(listOf(row).asStable(), buildCarouselRowLookups(listOf(row)))
        val uiState = HomeUiState(
            isLoading = false, catalogRows = listOf(catalog), homeRows = listOf(HomeRow.Catalog(catalog)),
            focusedPosterBackdropExpandEnabled = true, focusedPosterBackdropExpandDelaySeconds = 1,
            posterCardWidthDp = 88, posterCardHeightDp = 132, posterLabelsEnabled = false
        )
        val enriching = mutableStateOf<String?>(null)
        val previews = mutableStateOf(emptyMap<String, MetaPreview>())
        val failed = mutableStateOf(emptySet<String>())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                val config = Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = 960
                    screenHeightDp = 540
                }
                CompositionLocalProvider(
                    LocalDensity provides Density(constraints.maxWidth / 960f),
                    LocalConfiguration provides config
                ) {
                    NuvioTheme {
                        ModernHomeContent(
                            uiState = uiState, modernPresentation = presentation, focusState = HomeScreenFocusState(),
                            enrichingItemId = enriching, enrichedPreviews = previews,
                            failedEnrichmentIds = failed, onNavigateToDetail = { _, _, _ -> },
                            onContinueWatchingClick = {}, onRequestTrailerPreview = { _, _, _, _ -> },
                            onLoadMoreCatalog = { _, _, _ -> }, onRemoveContinueWatching = { _, _, _, _ -> },
                            onSaveFocusState = { _, _, _, _, _, _, _, _ -> }
                        )
                    }
                }
            }
        }
        val inHorizontalRow = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
        val cards = compose.onAllNodes(hasClickAction() and inHorizontalRow)
        fun bounds() = cards.fetchSemanticsNodes()
            .map { CardBounds(it.positionInRoot.x.toInt(), it.size.width) }
            .sortedBy { it.left }
        compose.mainClock.advanceTimeBy(500)
        cards[0].assertIsFocused()
        val folded = bounds()
        assertEquals(4, folded.size)
        assertEquals("The first focus must dwell before opening", folded[1].width, folded[0].width)
        compose.mainClock.advanceTimeBy(1_500)
        val opened = bounds()
        assertTrue(opened[0].width > folded[0].width)

        fun advanceAndCheckBystanders(frames: Int) {
            repeat(frames) {
                compose.mainClock.advanceTimeByFrame()
                val current = bounds()
                assertEquals(opened.sumOf { it.width }, current.sumOf { it.width })
                assertEquals(opened.drop(2), current.drop(2))
            }
        }
        press(Key.DirectionRight)
        cards[1].assertIsFocused()
        advanceAndCheckBystanders(4)
        val midway = bounds()
        assertTrue("Modern starts the handoff during the new title's dwell",
            midway[0].width > folded[0].width && midway[1].width > folded[1].width)
        press(Key.DirectionLeft)
        cards[0].assertIsFocused()
        advanceAndCheckBystanders(20)
        assertEquals(opened, bounds())
    }

    private data class CardBounds(val left: Int, val width: Int)

    private fun geometry() = compose.runOnIdle {
        listState.layoutInfo.visibleItemsInfo.map { CardBounds(it.offset, it.size) }
    }

    private fun press(key: Key, expectedIndex: Int? = null) {
        compose.onRoot().performKeyInput { pressKey(key) }
        if (expectedIndex != null) compose.runOnIdle { assertEquals(expectedIndex, focusedIndex) }
    }

    private fun catalog(shapes: List<PosterShape>) = CatalogRow(
        addonId = "test", addonName = "Test", addonBaseUrl = "", catalogId = "films",
        catalogName = "Films", type = ContentType.MOVIE, hasMore = false,
        items = shapes.mapIndexed { index, shape ->
            MetaPreview(
                id = "film-$index", name = "Film $index", type = ContentType.MOVIE, posterShape = shape,
                poster = null, background = null, logo = null, description = null, releaseInfo = null,
                imdbRating = null, genres = emptyList()
            )
        }
    )

    private fun setUpRow(shapes: List<PosterShape>, viewportWidth: Dp? = null): List<CardBounds> {
        val catalog = catalog(shapes)
        val outside = FocusRequester()
        val entry = FocusRequester()
        compose.setContent {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                CompositionLocalProvider(LocalDensity provides Density(constraints.maxWidth / 960f)) {
                    NuvioTheme {
                        Column {
                            Box(Modifier.size(48.dp).testTag("outside").focusRequester(outside)
                                .focusProperties { down = entry }.focusable())
                            listState = rememberLazyListState()
                            CatalogRowSection(
                                catalogRow = catalog, onItemClick = { _, _, _ -> },
                                modifier = viewportWidth?.let { Modifier.width(it) } ?: Modifier,
                                listState = listState, entryFocusRequester = entry, upFocusRequester = outside,
                                onItemFocused = { focusedIndex = it }, slideExpandedPoster = true,
                                focusedPosterBackdropExpandEnabled = true, focusedPosterBackdropExpandDelaySeconds = 1,
                                posterCardStyle = PosterCardStyle(width = 88.dp, height = 132.dp, focusedScale = 1f),
                                showPosterLabels = false
                            )
                        }
                    }
                }
            }
        }
        compose.runOnIdle { outside.requestFocus() }
        compose.onNodeWithTag("outside").assertIsFocused()
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(2_000)
        return geometry().also {
            if (viewportWidth == null) assertEquals("All posters fit in the viewport", shapes.size, it.size)
        }
    }
}
