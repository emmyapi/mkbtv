package com.nuvio.tv.ui.components

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.size.Size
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
    private lateinit var composeView: View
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
    fun classicKeepsAPreviousPosterPeekAndStopsAtTheRealEnd() {
        val count = 12
        setUpRow(List(count) { PosterShape.POSTER }, viewportWidth = 620.dp)
        press(Key.DirectionDown, 0)
        compose.mainClock.advanceTimeBy(2_000)
        val openWidth = geometry().first().width

        fun checkAnchor(index: Int) = compose.runOnIdle {
            val layout = listState.layoutInfo
            val card = layout.visibleItemsInfo.single { it.index == index }
            val previous = layout.visibleItemsInfo.single { it.index == index - 1 }
            assertEquals("Focused item $index aligns with the first item's inset", 0, card.offset)
            assertEquals(openWidth, card.size)
            assertTrue("Part of the previous poster remains visible",
                previous.offset < layout.viewportStartOffset && previous.offset + previous.size > layout.viewportStartOffset)
        }

        for (index in 1..4) {
            press(Key.DirectionRight, index)
            compose.mainClock.advanceTimeBy(800)
            checkAnchor(index)
        }
        press(Key.DirectionLeft, 3)
        compose.mainClock.advanceTimeBy(800)
        checkAnchor(3)
        for (index in 4 until count) {
            press(Key.DirectionRight, index)
            compose.mainClock.advanceTimeBy(800)
        }
        compose.runOnIdle {
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.single { it.index == count - 1 }
            assertTrue("At the end the focused item lies beyond the usual anchor", last.offset > 0)
            assertEquals(layout.viewportEndOffset - layout.afterContentPadding, last.offset + last.size)
            assertTrue("No additional scroll is available", !listState.canScrollForward)
        }
    }

    @Test
    fun modernKeepsAPreviousPosterPeekAndStopsAtTheRealEnd() {
        val count = 14
        setUpModern(catalog(List(count) { PosterShape.POSTER }))
        compose.mainClock.advanceTimeBy(2_000)
        val first = focusedBounds()
        val screenWidth = compose.onRoot().fetchSemanticsNode().size.width

        fun checkAnchor() {
            val card = focusedBounds()
            assertEquals(first, card)
            val previous = rowCardBounds().last { it.left < card.left }
            assertTrue("Previous poster peeks through the left edge", previous.left < 0 && previous.left + previous.width > 0)
        }

        repeat(3) {
            press(Key.DirectionRight)
            compose.mainClock.advanceTimeBy(800)
            checkAnchor()
        }
        press(Key.DirectionLeft)
        compose.mainClock.advanceTimeBy(800)
        checkAnchor()
        repeat(count - 3) {
            press(Key.DirectionRight)
            compose.mainClock.advanceTimeBy(800)
        }
        val last = focusedBounds()
        assertTrue("The natural content end limits the terminal focus scroll", last.left > first.left)
        assertEquals("The last item retains the row's symmetric end padding",
            screenWidth - first.left, last.left + last.width)
    }

    @Test
    fun classicLastCardOpensAgainstTheContentEndOnEveryFrame() = checkFirstExpansionAtEnd(modern = false)

    @Test
    fun modernLastCardOpensAgainstTheContentEndOnEveryFrame() = checkFirstExpansionAtEnd(modern = true)

    private fun checkFirstExpansionAtEnd(modern: Boolean) {
        val lastIndex = 10
        val shapes = List(lastIndex + 1) { PosterShape.POSTER }
        if (modern) {
            setUpModern(catalog(shapes))
            compose.mainClock.advanceTimeBy(250)
        } else {
            setUpRow(shapes, viewportWidth = 620.dp)
            press(Key.DirectionDown, 0)
        }
        val first = focusedBounds()
        for (index in 1..lastIndex) {
            press(Key.DirectionRight, if (modern) null else index)
            // Finish the compact focus scroll before permitting the initial one-second dwell.
            compose.mainClock.advanceTimeBy(400)
        }

        val compact = focusedBounds()
        assertEquals("The last card must still be compact", first.width, compact.width)
        val expectedEnd = if (modern) {
            compose.onRoot().fetchSemanticsNode().size.width - first.left
        } else compose.runOnIdle {
            val info = listState.layoutInfo
            info.viewportEndOffset - info.viewportStartOffset - info.afterContentPadding
        }
        assertEquals("The compact row has reached its content end", expectedEnd, compact.left + compact.width)

        val measuredWidths = mutableSetOf<Int>()
        repeat(95) {
            compose.mainClock.advanceTimeByFrame()
            val card = focusedBounds()
            measuredWidths.add(card.width)
            assertTrue("At width ${card.width}, the content end should stay at $expectedEnd, measured ${card.left + card.width}",
                kotlin.math.abs(card.left + card.width - expectedEnd) <= 2)
        }
        assertTrue("Measured multiple intermediate widths during the opening", measuredWidths.size >= 4)
        assertTrue("The last poster stayed open", focusedBounds().width > compact.width)
    }

    @Test
    fun modernHomeWaitsForItsFirstDwellThenSlidesOnDpadAndReversesBeforeTheNextDwell() {
        setUpModern(catalog(List(4) { PosterShape.POSTER }))
        val cards = rowCards()
        compose.mainClock.advanceTimeBy(500)
        cards[0].assertIsFocused()
        val folded = rowCardBounds()
        assertEquals(4, folded.size)
        assertEquals("The first focus must dwell before opening", folded[1].width, folded[0].width)
        compose.mainClock.advanceTimeBy(1_500)
        val opened = rowCardBounds()
        assertTrue(opened[0].width > folded[0].width)

        fun advanceAndCheckBystanders(frames: Int) {
            repeat(frames) {
                compose.mainClock.advanceTimeByFrame()
                val current = rowCardBounds()
                assertEquals(opened.sumOf { it.width }, current.sumOf { it.width })
                assertEquals(opened.drop(2), current.drop(2))
            }
        }
        press(Key.DirectionRight)
        cards[1].assertIsFocused()
        advanceAndCheckBystanders(4)
        val midway = rowCardBounds()
        assertTrue("Modern starts the handoff during the new title's dwell",
            midway[0].width > folded[0].width && midway[1].width > folded[1].width)
        press(Key.DirectionLeft)
        cards[0].assertIsFocused()
        advanceAndCheckBystanders(20)
        assertEquals(opened, rowCardBounds())
    }

    @Test
    fun classicShowsPreparedWideArtworkAsSoonAsTheCardGrows() = checkArtworkHandoff(modern = false)

    @Test
    fun modernShowsPreparedWideArtworkAsSoonAsTheCardGrows() = checkArtworkHandoff(modern = true)

    private fun checkArtworkHandoff(modern: Boolean) {
        val initial = catalog(List(5) { PosterShape.POSTER })
        val catalog = initial.copy(items = initial.items.mapIndexed { index, item ->
            item.copy(
                poster = "https://home.invalid/portrait-$index",
                background = when (index) {
                    2 -> "https://home.invalid/slow"
                    3 -> "https://home.invalid/portrait-3"
                    4 -> if (modern) "https://home.invalid/failed-catalog" else "https://home.invalid/backdrop-4"
                    else -> "https://home.invalid/backdrop-$index"
                },
                landscapePoster = when (index) {
                    1 -> "https://home.invalid/wide-1"
                    4 -> "https://home.invalid/failed-custom"
                    else -> null
                }
            )
        })
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PosterArtworkFixture(context).use { fixture ->
            if (modern) {
                val enriched = listOf(0, 4).associate { index ->
                    val item = catalog.items[index]
                    item.id to item.copy(background = "https://home.invalid/enriched-$index")
                }
                setUpModern(catalog, enriched)
            } else {
                setUpRow(catalog)
                press(Key.DirectionDown, 0)
            }
            compose.mainClock.advanceTimeBy(500)
            val compact = focusedBounds().width
            assertFocusedArtwork(Color.Red, "First title's compact poster")
            fun advanceToFirstGrowingFrame() {
                repeat(90) {
                    compose.mainClock.advanceTimeByFrame()
                    if (focusedBounds().width > compact) return
                }
                throw AssertionError("Focused poster never grew past its compact width")
            }
            advanceToFirstGrowingFrame()
            assertFocusedArtwork(Color.Green, "First title's backdrop on the first growing frame")
            compose.mainClock.advanceTimeBy(400)
            val openCard = focusedCard().fetchSemanticsNode()
            val wideRequest = Size(openCard.size.width, openCard.size.height)
            assertTrue("The adjacent landscape image should already be prepared for the full card at $wideRequest, got ${fixture.sizes}",
                fixture.sizes["wide-1"]?.contains(wideRequest) == true)

            press(Key.DirectionRight)
            advanceToFirstGrowingFrame()
            assertFocusedArtwork(Color.Magenta, "Incoming title's custom landscape on its first growing frame")
            press(Key.DirectionLeft)
            compose.mainClock.advanceTimeByFrame()
            assertFocusedArtwork(Color.Green, "Reversing restores the first title's own backdrop")
            press(Key.DirectionRight)
            compose.mainClock.advanceTimeBy(400)
            assertFocusedArtwork(Color.Magenta, "Second title's settled landscape")
            val widePixels = focusedPixels()
            val detailY = widePixels.height / 5
            // The fixture's bars occupy 7–88% of the source, inside the card's own focus ring.
            val detailBand = (widePixels.width * 0.04f).toInt() until (widePixels.width * 0.93f).toInt()
            val whiteBars = detailBand.count { x ->
                widePixels[x, detailY].matches(Color.White) && !widePixels[x - 1, detailY].matches(Color.White)
            }
            assertEquals("The full widescreen detail band remains visible", 12, whiteBars)

            press(Key.DirectionRight)
            compose.mainClock.advanceTimeBy(400)
            fun assertPortraitFallback(reason: String) {
                val pixels = focusedPixels()
                val y = pixels.height / 3
                val portraitPixels = (0 until pixels.width).count { x -> pixels[x, y].matches(Color.Cyan) }
                assertTrue("$reason should keep the $compact px portrait at its own size, saw $portraitPixels in ${pixels.width}",
                    portraitPixels in (compact - 5)..(compact + 5) && pixels.width > compact)
            }
            assertTrue("The third title has an outstanding backdrop request", fixture.sizes.containsKey("slow"))
            assertPortraitFallback("Pending backdrop")
            compose.runOnIdle { fixture.failLastBackdrop.complete(Unit) }
            compose.mainClock.advanceTimeBy(500)
            assertPortraitFallback("Failed backdrop")

            press(Key.DirectionRight)
            compose.mainClock.advanceTimeBy(500)
            val posterOnly = focusedPixels()
            val filled = (0 until posterOnly.width).count { x -> posterOnly[x, posterOnly.height / 3].matches(Color.Yellow) }
            assertTrue("A catalog with only one source retains the full-width poster fallback, saw $filled of ${posterOnly.width} pixels",
                filled >= posterOnly.width - 8 && posterOnly.width > compact)

            press(Key.DirectionRight)
            compose.mainClock.advanceTimeBy(500)
            assertTrue("The custom landscape was attempted", fixture.sizes.containsKey("failed-custom"))
            if (modern) assertTrue("The catalog background was tried before the enriched fallback",
                fixture.sizes.containsKey("failed-catalog"))
            assertFocusedArtwork(Color.Green, "Plain backdrop fallback after the custom artwork failed")
            focusedCard().assert(hasText("Film 4"))
        }
    }

    private fun Color.matches(expected: Color): Boolean =
        channelMatches(red, expected.red) && channelMatches(green, expected.green) && channelMatches(blue, expected.blue)

    private fun channelMatches(actual: Float, wanted: Float) = if (wanted == 0f) actual < 0.25f else actual > 0.65f

    // Draw the same measured Compose hierarchy without waiting for a PixelCopy / window frame.
    // Reading pixels must leave the manually stepped animation clock at the sampled frame.
    private fun focusedPixels() = focusedCard().fetchSemanticsNode().let { card ->
        val position = card.positionInRoot
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(card.size.width, card.size.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.translate(-position.x, -position.y)
            composeView.draw(canvas)
            bitmap.asImageBitmap().toPixelMap()
        }
    }

    private fun assertFocusedArtwork(expected: Color, reason: String) {
        val pixels = focusedPixels()
        val sample = pixels[pixels.width / 2, pixels.height / 3]
        assertTrue("$reason should render $expected, got $sample", sample.matches(expected))
    }

    private fun setUpModern(catalog: CatalogRow, enriched: Map<String, MetaPreview> = emptyMap()) {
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
        val previews = mutableStateOf(enriched)
        val failed = mutableStateOf(emptySet<String>())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            composeView = LocalView.current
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
    }

    private fun rowCards() = compose.onAllNodes(hasClickAction() and hasAnyAncestor(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
    ))

    private fun rowCardBounds() = rowCards().fetchSemanticsNodes()
        .map { CardBounds(it.positionInRoot.x.toInt(), it.size.width) }
        .sortedBy { it.left }

    private fun focusedCard() = compose.onNode(isFocused() and hasClickAction())

    private fun focusedBounds() = focusedCard().fetchSemanticsNode().let {
        CardBounds(it.positionInRoot.x.toInt(), it.size.width)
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

    private fun setUpRow(shapes: List<PosterShape>, viewportWidth: Dp? = null): List<CardBounds> =
        setUpRow(catalog(shapes), viewportWidth)

    private fun setUpRow(catalog: CatalogRow, viewportWidth: Dp? = null): List<CardBounds> {
        val outside = FocusRequester()
        val entry = FocusRequester()
        compose.setContent {
            composeView = LocalView.current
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
            if (viewportWidth == null) assertEquals("All posters fit in the viewport", catalog.items.size, it.size)
        }
    }
}
