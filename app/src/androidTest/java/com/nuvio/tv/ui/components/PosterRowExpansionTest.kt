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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.size.Size
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.LocalSidebarExpanded
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.FocusedPosterTrailerPlaybackTarget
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
import kotlin.math.abs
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
    private lateinit var displayedCatalog: MutableState<CatalogRow>
    private val wideOnFocus = mutableStateOf(true)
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
        assertTrue("The new receiver grows during the handoff", geometry()[3].width > folded[3].width)

        press(Key.DirectionLeft, 2)
        checkTransferFrame()
        advanceFrames(40, receiver = 2)
        val settled = geometry()
        assertEquals(folded[1].width, settled[1].width)
        assertEquals(folded[2].width + extra, settled[2].width)
        assertEquals(folded[3].width, settled[3].width)
    }

    @Test
    fun landscapeKeepsItsSizeAndReturningToTheRowStartsOpeningImmediately() {
        val folded = setUpRow(listOf(PosterShape.POSTER, PosterShape.LANDSCAPE, PosterShape.POSTER))
        press(Key.DirectionDown, 0)
        compose.mainClock.advanceTimeBy(64)
        val firstOpening = geometry().first().width
        compose.mainClock.advanceTimeBy(224)
        val openWidth = geometry().first().width
        assertTrue("First focus starts growing immediately", firstOpening in (folded.first().width + 1) until openWidth)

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
        assertEquals("The open row hands off to its last poster", openWidth, geometry().last().width)
        press(Key.DirectionUp)
        compose.onNodeWithTag("outside").assertIsFocused()
        compose.mainClock.advanceTimeBy(500)
        assertEquals("Leaving the row closes it", folded, geometry())

        press(Key.DirectionDown, 2)
        compose.mainClock.advanceTimeBy(64)
        assertTrue("Returning starts opening the remembered card immediately",
            geometry().last().width in (folded.last().width + 1) until openWidth)
        press(Key.DirectionUp)
        compose.onNodeWithTag("outside").assertIsFocused()
        compose.mainClock.advanceTimeBy(1_500)
        assertEquals("Leaving mid-animation closes the row", folded, geometry())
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
    fun classicRightHandoffScrollsLeftWithoutReversing() = checkForwardHandoff(modern = false)

    @Test
    fun modernRightHandoffScrollsLeftWithoutReversing() = checkForwardHandoff(modern = true)

    @Test
    fun classicRtlForwardHandoffScrollsRightWithoutReversing() = checkForwardHandoff(modern = false, rtl = true)

    @Test
    fun modernRtlForwardHandoffScrollsRightWithoutReversing() = checkForwardHandoff(modern = true, rtl = true)

    private fun checkForwardHandoff(modern: Boolean, rtl: Boolean = false) {
        val shapes = List(14) { PosterShape.POSTER }
        val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        val forward = if (rtl) Key.DirectionLeft else Key.DirectionRight
        fun CardBounds.leading() = if (rtl) -(left + width) else left
        fun nextAfter(leading: Int) = rowCardBounds().map { it.leading() }.filter { it > leading }.min()
        if (modern) {
            setUpModern(catalog(shapes), direction = direction)
        } else {
            setUpRow(catalog(shapes), viewportWidth = 620.dp, direction = direction)
            press(Key.DirectionDown, 0)
        }
        compose.mainClock.advanceTimeBy(2_000)
        val anchor = focusedBounds()
        press(forward)
        compose.mainClock.advanceTimeBy(800)
        assertEquals(anchor, focusedBounds())

        var nearestReceiver = nextAfter(anchor.leading())
        var nearestBystander = nextAfter(nearestReceiver)
        var movingFrames = 0
        press(forward)
        repeat(41) { frame ->
            if (frame > 0) compose.mainClock.advanceTimeByFrame()
            val card = focusedBounds().leading()
            val next = nextAfter(card)
            assertTrue("Frame $frame moved the focused poster away from the inset ($nearestReceiver to $card)",
                card <= nearestReceiver + 1)
            assertTrue("Frame $frame moved the next poster away from the inset ($nearestBystander to $next)",
                next <= nearestBystander + 1)
            assertTrue("Frame $frame passed the inset at ${anchor.leading()}: $card", card >= anchor.leading() - 1)
            if (card < nearestReceiver) movingFrames++
            nearestReceiver = minOf(nearestReceiver, card)
            nearestBystander = minOf(nearestBystander, next)
        }
        assertEquals("Handoff settles with the usual inset", anchor, focusedBounds())
        assertTrue("Focus traveled across multiple frames", movingFrames >= 3)
    }

    @Test
    fun classicRerankDuringHandoffKeepsTheFocusedTitleAtTheInset() = checkRerankDuringHandoff(modern = false)

    @Test
    fun modernRerankDuringHandoffKeepsTheFocusedTitleAtTheInset() = checkRerankDuringHandoff(modern = true)

    private fun checkRerankDuringHandoff(modern: Boolean) {
        val original = catalog(List(14) { PosterShape.POSTER })
        if (modern) {
            setUpModern(original)
        } else {
            setUpRow(original, viewportWidth = 620.dp)
            press(Key.DirectionDown, 0)
        }
        compose.mainClock.advanceTimeBy(2_000)
        val anchor = focusedBounds()
        val compact = rowCardBounds().first { it.left > anchor.left }.width
        press(Key.DirectionRight)
        compose.mainClock.advanceTimeBy(400)
        press(Key.DirectionRight)
        repeat(4) { compose.mainClock.advanceTimeByFrame() }
        var previousWidth = focusedBounds().width
        assertTrue("Rerank lands midway through handoff", previousWidth in (compact + 1) until anchor.width)

        // Film 2 moves into the donor's old slot and Film 1 takes the receiver's old index.
        val swapped = original.items.toMutableList().apply { java.util.Collections.swap(this, 1, 2) }
        compose.runOnIdle { displayedCatalog.value = original.copy(items = swapped) }
        repeat(20) { frame ->
            compose.mainClock.advanceTimeByFrame()
            focusedCard().assert(hasContentDescription("Film 2") or hasText("Film 2"))
            val bounds = focusedBounds()
            assertTrue("The relocated title continues opening", bounds.width >= previousWidth)
            if (frame > 0) assertEquals("Frame $frame positions Film 2 at the inset", anchor.left, bounds.left)
            previousWidth = bounds.width
        }
        assertEquals(anchor, focusedBounds())
        press(Key.DirectionRight)
        compose.mainClock.advanceTimeBy(400)
        focusedCard().assert(hasContentDescription("Film 1") or hasText("Film 1"))
    }

    @Test
    fun classicLastCardOpensAgainstTheContentEndOnEveryFrame() = checkFirstExpansionAtEnd(modern = false)

    @Test
    fun modernLastCardOpensAgainstTheContentEndOnEveryFrame() = checkFirstExpansionAtEnd(modern = true)

    private fun checkFirstExpansionAtEnd(modern: Boolean) {
        val lastIndex = 10
        val shapes = List(lastIndex + 1) { PosterShape.POSTER }
        wideOnFocus.value = false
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

        compose.runOnIdle { wideOnFocus.value = true }
        val measuredWidths = mutableSetOf<Int>()
        repeat(20) {
            compose.mainClock.advanceTimeByFrame()
            val card = focusedBounds()
            measuredWidths.add(card.width)
            assertTrue("At width ${card.width}, the content end should stay at $expectedEnd, measured ${card.left + card.width}",
                abs(card.left + card.width - expectedEnd) <= 2)
        }
        assertTrue("Measured multiple intermediate widths during the opening", measuredWidths.size >= 4)
        assertTrue("The last poster stayed open", focusedBounds().width > compact.width)
    }

    @Test
    fun modernHomeOpensOnFirstFocusAndReversesMidHandoff() {
        setUpModern(catalog(List(4) { PosterShape.POSTER }))
        val cards = rowCards()
        awaitCatalogFocus()
        cards[0].assertIsFocused()
        val compact = rowCardBounds()[1].width
        compose.mainClock.advanceTimeBy(64)
        val opening = focusedBounds().width
        compose.mainClock.advanceTimeBy(224)
        val opened = rowCardBounds()
        assertTrue("The first card starts opening on focus", opening in (compact + 1) until opened[0].width)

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
        assertTrue("Both titles participate in the same handoff",
            midway[0].width > compact && midway[1].width > compact)
        press(Key.DirectionLeft)
        cards[0].assertIsFocused()
        advanceAndCheckBystanders(20)
        assertEquals(opened, rowCardBounds())
    }

    @Test
    fun modernSidebarAndShelfEntryOpenImmediatelyWithHeroTrailerSelected() {
        val first = catalog(List(4) { PosterShape.POSTER })
        val next = first.copy(
            catalogId = "series", catalogName = "Series",
            items = listOf(first.items.first().copy(id = "show-0", name = "Show 0"))
        )
        setUpModern(first, secondRow = next, heroTrailers = true)
        compose.mainClock.advanceTimeBy(600)
        focusedCard().assert(hasContentDescription("Film 0") or hasText("Film 0"))
        val wide = focusedBounds().width
        press(Key.DirectionLeft)
        compose.onNodeWithTag("sidebar").assertIsFocused()
        compose.mainClock.advanceTimeBy(320)
        val compact = rowCardBounds().first().width
        assertTrue(wide > compact)

        fun assertOpensOnEntry(title: String) {
            compose.mainClock.advanceTimeBy(64)
            focusedCard().assert(hasContentDescription(title) or hasText(title))
            assertTrue("$title opens while the trailer is still settling",
                focusedBounds().width in (compact + 1) until wide)
            compose.mainClock.advanceTimeBy(224)
            assertEquals(wide, focusedBounds().width)
        }
        press(Key.DirectionRight)
        assertOpensOnEntry("Film 0")
        press(Key.DirectionDown)
        assertOpensOnEntry("Show 0")
    }

    @Test
    fun modernNarrowFocusKeepsPostersCompactAndRequestsTheHeroTrailer() {
        wideOnFocus.value = false
        var requestedTrailerId: String? = null
        setUpModern(catalog(List(4) { PosterShape.POSTER }), heroTrailers = true) {
            requestedTrailerId = it
        }
        awaitCatalogFocus()
        val compact = rowCardBounds()[1].width
        fun assertCompact() = rowCardBounds().forEach { assertEquals(compact, it.width) }
        repeat(20) {
            compose.mainClock.advanceTimeByFrame()
            assertCompact()
        }
        press(Key.DirectionRight)
        rowCards()[1].assertIsFocused()
        repeat(20) {
            compose.mainClock.advanceTimeByFrame()
            assertCompact()
        }
        compose.mainClock.advanceTimeBy(11_000)
        assertCompact()
        compose.runOnIdle { assertEquals("film-1", requestedTrailerId) }
    }

    @Test
    fun classicBlendsPreparedArtworkWithCardWidthAndFadesInLateArtwork() = checkArtworkHandoff(modern = false)

    @Test
    fun modernBlendsPreparedArtworkWithCardWidthAndFadesInLateArtwork() = checkArtworkHandoff(modern = true)

    @Test
    fun modernKeepsTheNextPosterVisibleWhenItsWideArtworkArrivesDuringFocus() {
        val row = catalog(List(3) { PosterShape.POSTER })
        val items = row.items.mapIndexed { index, item ->
            item.copy(poster = "https://home.invalid/portrait-$index", background = null, landscapePoster = null)
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PosterArtworkFixture(context).use { fixture ->
            setUpModern(row.copy(items = items))
            awaitCatalogFocus()
            compose.mainClock.advanceTimeBy(500)
            press(Key.DirectionRight)
            compose.mainClock.advanceTimeByFrame()
            assertFocusedArtwork(Color.Blue, "The second title is already visible")
            compose.runOnIdle {
                displayedCatalog.value = row.copy(items = items.toMutableList().apply {
                    this[1] = this[1].copy(poster = "https://home.invalid/pending-portrait",
                        background = "https://home.invalid/cold-success")
                })
            }
            repeat(12) {
                compose.mainClock.advanceTimeByFrame()
                assertFocusedArtwork(Color.Blue, "Visible poster survives both outstanding image requests")
            }
            assertTrue(fixture.sizes.containsKey("cold-success"))
            compose.runOnIdle { fixture.releaseColdBackdrop.complete(Unit) }
            compose.mainClock.advanceTimeBy(500)
            assertFocusedArtwork(Color.Green, "The new wide image is displayed")
        }
    }

    @Test
    fun modernRowChangeUncoversPreparedArtworkWithoutBlending() {
        fun url(name: String) = "https://home.invalid/$name"
        val films = catalog(List(5) { PosterShape.POSTER }).let { row ->
            row.copy(items = row.items.mapIndexed { index, item ->
                item.copy(poster = url("portrait-$index"), background = url(if (index == 0) "backdrop-0" else "film-wide-$index"))
            })
        }
        val shows = films.copy(catalogId = "series", catalogName = "Series", items = List(2) { index ->
            films.items[index].copy(id = "show-$index", name = "Show $index", poster = url("portrait-1"),
                background = null, landscapePoster = url(if (index == 0) "wide-1" else "show-wide-1"))
        })
        PosterArtworkFixture(InstrumentationRegistry.getInstrumentation().targetContext).use { fixture ->
            setUpModern(films, secondRow = shows)
            awaitCatalogFocus()
            compose.mainClock.advanceTimeBy(500)
            assertTrue("The landing card and three neighbors are requested: ${fixture.sizes.keys}",
                fixture.sizes.keys.containsAll(listOf("wide-1", "film-wide-1", "film-wide-2", "film-wide-3")))
            assertTrue("Nothing further is requested: ${fixture.sizes.keys}",
                fixture.sizes.keys.none { it == "film-wide-4" || it == "show-wide-1" })
            val full = focusedBounds().width
            val compact = rowCardBounds().minOf { it.width }

            // The white bars sit at fixed places on the wide artwork, so they show any movement or scaling.
            fun bars(): List<Int> {
                val pixels = focusedPixels()
                val y = pixels.height / 5
                return (6 until pixels.width - 6).filter { x ->
                    pixels[x, y].matches(Color.White) && !pixels[x - 1, y].matches(Color.White)
                }.map { it - pixels.width / 2 }
            }

            fun changeRow(key: Key, to: String, entering: Color, checkLeaving: () -> Unit = {}): List<List<Int>> {
                press(key)
                val widths = mutableSetOf<Int>()
                val barFrames = List(24) { frame ->
                    if (frame > 0) compose.mainClock.advanceTimeByFrame()
                    focusedCard().assert(hasContentDescription(to))
                    val card = focusedCard().fetchSemanticsNode()
                    val opening = sampleArtwork(card)
                    // A row coming from above starts behind the hero.
                    if (card.boundsInRoot.top < card.positionInRoot.y + card.size.height / 3) {
                        widths += opening.width
                        assertTrue("Frame $frame at ${opening.width} px shows $entering, got ${opening.color}",
                            opening.color.matches(entering))
                    }
                    checkLeaving()
                    bars()
                }
                assertTrue("Several widths were drawn: $widths", widths.count { it in (compact + 1) until full } >= 4)
                assertEquals(full, widths.max())
                return barFrames
            }

            val opening = changeRow(Key.DirectionDown, "Show 0", Color.Magenta)
            val settled = opening.last()
            assertEquals("The whole wide image is visible in the end", 12, settled.size)
            assertTrue("The card starts with the middle of the image", opening.first().size in 1 until 12)
            for (frame in opening) for (bar in frame) {
                assertTrue("A bar at $bar is not where the open card has it: $settled", settled.any { abs(it - bar) <= 1 })
            }

            // Going up keeps the row below on screen, so its closing card can be read as well.
            val show = compose.onNode(hasClickAction() and hasContentDescription("Show 0")).fetchSemanticsNode()
            val closingWidths = mutableSetOf<Int>()
            changeRow(Key.DirectionUp, "Film 0", Color.Green) {
                val closing = sampleArtwork(show)
                closingWidths += closing.width
                assertTrue("The closing card keeps its wide image at ${closing.width} px, got ${closing.color}",
                    closing.color.matches(Color.Magenta) || closing.width == compact && closing.color.matches(Color.Blue))
            }
            assertTrue("Several closing widths were drawn: $closingWidths", closingWidths.size >= 5)
            assertTrue("The closed card shows its poster again", sampleArtwork(show).color.matches(Color.Blue))

            press(Key.DirectionDown)
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            press(Key.DirectionUp)
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            press(Key.DirectionDown)
            repeat(20) {
                assertFocusedArtwork(Color.Magenta, "Turning back midway keeps the wide image")
                compose.mainClock.advanceTimeByFrame()
            }

            compose.runOnIdle {
                displayedCatalog.value = films.copy(items = films.items.toMutableList().apply {
                    this[0] = this[0].copy(background = url("cold-success"))
                })
            }
            compose.mainClock.advanceTimeByFrame()
            press(Key.DirectionUp)
            compose.mainClock.advanceTimeBy(800)
            assertFocusedArtwork(Color.Red, "The poster stays until the wide image is loaded")
            compose.runOnIdle { fixture.releaseColdBackdrop.complete(Unit) }
            repeat(12) {
                compose.mainClock.advanceTimeByFrame()
                val color = sampleArtwork(focusedCard().fetchSemanticsNode()).color
                assertTrue("Late artwork replaces the poster without blending, got $color",
                    color.matches(Color.Red) || color.matches(Color.Green))
            }
            assertFocusedArtwork(Color.Green, "The late wide image is displayed")
        }
    }

    @Test
    fun modernPreloadsTheThirdBackdropWithoutChangingItsCompactPoster() =
        checkThirdPosterDuringPreload(enrichAfterFocus = false)

    @Test
    fun modernKeepsTheThirdPosterWhenAdjacentEnrichmentSuppliesItsFirstBackdrop() =
        checkThirdPosterDuringPreload(enrichAfterFocus = true)

    private fun checkThirdPosterDuringPreload(enrichAfterFocus: Boolean) {
        val row = catalog(List(4) { PosterShape.POSTER })
        val wideUrl = "https://home.invalid/cold-success"
        val items = row.items.mapIndexed { index, item ->
            item.copy(
                poster = "https://home.invalid/portrait-$index",
                background = when (index) {
                    0, 1 -> "https://home.invalid/backdrop-$index"
                    2 -> wideUrl.takeUnless { enrichAfterFocus }
                    else -> null
                }
            )
        }
        val third = items[2]
        val previews = mutableStateOf(emptyMap<String, MetaPreview>())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PosterArtworkFixture(context).use { fixture ->
            setUpModern(row.copy(items = items), enriched = previews, onPreloadAdjacentItem = { item ->
                if (enrichAfterFocus && item.id == third.id) {
                    previews.value = mapOf(third.id to third.copy(background = wideUrl))
                }
            })
            awaitCatalogFocus()
            compose.mainClock.advanceTimeBy(500)
            focusedCard().assert(hasContentDescription(items.first().name))
            val expandedSize = focusedCard().fetchSemanticsNode().size
            val wideRequestSize = Size(expandedSize.width, expandedSize.height)
            val thirdCard = compose.onNode(hasClickAction() and hasContentDescription(third.name))
            val original = cardPixels(thirdCard.fetchSemanticsNode())
            assertTrue(original[original.width / 2, original.height / 2].matches(Color.Cyan))
            fun checkThirdPoster() {
                val pixels = cardPixels(thirdCard.fetchSemanticsNode())
                assertEquals(original.width, pixels.width)
                assertEquals(original.height, pixels.height)
                for (column in 1..3) {
                    for (row in 1..3) {
                        val x = original.width * column / 4
                        val y = original.height * row / 4
                        assertEquals("Third poster changed at ($x, $y)", original[x, y], pixels[x, y])
                    }
                }
            }
            if (enrichAfterFocus) {
                assertTrue("Third backdrop URL has not yet been supplied", !fixture.sizes.containsKey("cold-success"))
            }
            fixture.holdRequestsFor("portrait-2")
            press(Key.DirectionRight)
            repeat(24) {
                compose.mainClock.advanceTimeByFrame()
                checkThirdPoster()
            }
            focusedCard().assert(hasContentDescription(items[1].name))
            assertTrue("Second title should preload the third backdrop at $wideRequestSize, got ${fixture.sizes["cold-success"]}",
                fixture.sizes["cold-success"]?.contains(wideRequestSize) == true)
            compose.runOnIdle { fixture.releaseColdBackdrop.complete(Unit) }
            repeat(16) {
                compose.mainClock.advanceTimeByFrame()
                checkThirdPoster()
            }
            focusedCard().assert(hasContentDescription(items[1].name))
            press(Key.DirectionRight)
            compose.mainClock.advanceTimeBy(500)
            focusedCard().assert(hasContentDescription(third.name))
            assertFocusedArtwork(Color.Green, "Third title shows the prepared backdrop on focus")
        }
    }

    private fun checkArtworkHandoff(modern: Boolean) {
        val initial = catalog(List(6) { PosterShape.POSTER })
        val catalog = initial.copy(items = initial.items.mapIndexed { index, item ->
            item.copy(
                poster = "https://home.invalid/portrait-$index",
                background = when (index) {
                    2 -> "https://home.invalid/slow"
                    3 -> "https://home.invalid/portrait-3"
                    4 -> if (modern) "https://home.invalid/failed-catalog" else "https://home.invalid/backdrop-4"
                    5 -> "https://home.invalid/cold-success"
                    else -> "https://home.invalid/backdrop-$index"
                },
                landscapePoster = when (index) {
                    1 -> "https://home.invalid/wide-1"
                    2 -> "https://home.invalid/slow"
                    4 -> "https://home.invalid/failed-custom"
                    else -> null
                }
            )
        })
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PosterArtworkFixture(context).use { fixture ->
            wideOnFocus.value = false
            if (modern) {
                val enriched = listOf(0, 4).associate { index ->
                    val item = catalog.items[index]
                    item.id to item.copy(background = "https://home.invalid/enriched-$index")
                }
                setUpModern(catalog, mutableStateOf(enriched))
            } else {
                setUpRow(catalog)
                press(Key.DirectionDown, 0)
            }
            awaitCatalogFocus()
            compose.mainClock.advanceTimeBy(500)
            val compact = focusedBounds().width
            assertFocusedArtwork(Color.Red, "First title's compact poster")
            compose.runOnIdle { wideOnFocus.value = true }
            val opening = List(32) {
                compose.mainClock.advanceTimeByFrame()
                sampleArtwork(focusedCard().fetchSemanticsNode())
            }
            val openCard = focusedCard().fetchSemanticsNode()
            val fullWidth = openCard.size.width
            assertTrue("Opening included several measured widths", opening.map { it.width }.distinct().size >= 4)
            assertTrue("The backdrop blends into the portrait over several frames",
                opening.count { it.color.red in 0.05f..0.95f && it.color.green in 0.05f..0.95f } >= 2)
            for (frame in opening) {
                val fraction = (frame.width - compact).toFloat() / (fullWidth - compact)
                assertTrue("The first backdrop appeared ahead of its width at $fraction: $frame",
                    frame.color.green <= fraction + 0.10f)
            }
            assertFocusedArtwork(Color.Green, "First title's settled backdrop")
            val wideRequest = Size(openCard.size.width, openCard.size.height)
            assertTrue("The adjacent landscape image should already be prepared for the full card at $wideRequest, got ${fixture.sizes}",
                fixture.sizes["wide-1"]?.contains(wideRequest) == true)

            press(Key.DirectionRight)
            fun sampleHandoff() {
                val nodes = rowCards().fetchSemanticsNodes().sortedBy { it.positionInRoot.x }
                assertArtworkBlend(sampleArtwork(nodes[0]), compact, fullWidth, Color.Red, Color.Green)
                assertArtworkBlend(sampleArtwork(nodes[1]), compact, fullWidth, Color.Blue, Color.Magenta)
            }
            repeat(4) {
                compose.mainClock.advanceTimeByFrame()
                sampleHandoff()
            }
            assertTrue("The reversal starts while both cards are partly open",
                focusedBounds().width in (compact + 1) until fullWidth)
            press(Key.DirectionLeft)
            repeat(20) {
                compose.mainClock.advanceTimeByFrame()
                sampleHandoff()
            }
            assertFocusedArtwork(Color.Green, "Reversing completes the first title's backdrop")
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
            fun fallbackTitleBrightness(): Float {
                val pixels = focusedPixels()
                // The white title adds red over both the dark margins and the cyan portrait.
                val titleArea = (pixels.width / 12) until (pixels.width * 2 / 3)
                return (pixels.height * 2 / 3 until pixels.height - 4).maxOf { y ->
                    titleArea.maxOf { x -> pixels[x, y].red }
                }
            }
            val beforeFailure = fallbackTitleBrightness()
            compose.runOnIdle { fixture.failLastBackdrop.complete(Unit) }
            val titleFrames = List(24) {
                compose.mainClock.advanceTimeByFrame()
                fallbackTitleBrightness()
            }
            assertPortraitFallback("Failed backdrop")
            focusedCard().assert(hasText("Film 2"))
            val revealed = titleFrames.last()
            assertTrue("A title appears over the failed custom landscape ($beforeFailure to $revealed)",
                revealed - beforeFailure > 0.5f)
            assertTrue("The fallback title fades in after the failed request: $titleFrames",
                titleFrames.count { it > beforeFailure + 0.05f && it < revealed - 0.05f } >= 2)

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

            press(Key.DirectionRight)
            compose.mainClock.advanceTimeBy(400)
            assertEquals(fullWidth, focusedBounds().width)
            assertTrue("The cold backdrop is still loading", fixture.sizes.containsKey("cold-success"))
            assertFocusedArtwork(Color.Red, "Cold backdrop keeps the current title's portrait visible")
            compose.runOnIdle { fixture.releaseColdBackdrop.complete(Unit) }
            var previous = 0f
            var intermediateFrames = 0
            repeat(30) {
                compose.mainClock.advanceTimeByFrame()
                val frame = sampleArtwork(focusedCard().fetchSemanticsNode())
                assertEquals("The already open card stays at its final width", fullWidth, frame.width)
                val greenShare = frame.color.green / (frame.color.red + frame.color.green)
                assertTrue("The late backdrop jumped from $previous to $greenShare",
                    greenShare >= previous - 0.015f && greenShare <= previous + 0.5f)
                if (greenShare in 0.05f..0.95f) intermediateFrames++
                previous = greenShare
            }
            assertTrue("A late result blends through intermediate frames", intermediateFrames >= 2)
            assertFocusedArtwork(Color.Green, "Settled cold backdrop")
        }
    }

    private data class ArtworkSample(val width: Int, val color: Color)

    private fun sampleArtwork(card: SemanticsNode): ArtworkSample {
        val pixels = cardPixels(card)
        return ArtworkSample(pixels.width, pixels[pixels.width / 2, pixels.height / 3])
    }

    private fun assertArtworkBlend(sample: ArtworkSample, compact: Int, wide: Int, portrait: Color, landscape: Color) {
        val progress = (sample.width - compact).toFloat() / (wide - compact)
        fun expected(start: Float, end: Float) = start + progress * (end - start)
        val actual = sample.color
        // The theme's overlay can slightly dim a channel at this sample point.
        assertTrue("Width ${sample.width} ($progress) should render the blend of $portrait and $landscape, got $actual",
            abs(actual.red - expected(portrait.red, landscape.red)) < 0.10f &&
                abs(actual.green - expected(portrait.green, landscape.green)) < 0.10f &&
                abs(actual.blue - expected(portrait.blue, landscape.blue)) < 0.10f)
    }

    private fun Color.matches(expected: Color): Boolean =
        channelMatches(red, expected.red) && channelMatches(green, expected.green) && channelMatches(blue, expected.blue)

    private fun channelMatches(actual: Float, wanted: Float) = if (wanted == 0f) actual < 0.25f else actual > 0.65f

    // Draw the same measured Compose hierarchy without waiting for a PixelCopy / window frame.
    // Reading pixels must leave the manually stepped animation clock at the sampled frame.
    private fun focusedPixels() = cardPixels(focusedCard().fetchSemanticsNode())

    private fun cardPixels(card: SemanticsNode) = compose.runOnIdle {
        val position = card.positionInRoot
        val bitmap = Bitmap.createBitmap(card.size.width, card.size.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.translate(-position.x, -position.y)
        composeView.draw(canvas)
        bitmap.asImageBitmap().toPixelMap()
    }

    private fun assertFocusedArtwork(expected: Color, reason: String) {
        val pixels = focusedPixels()
        val sample = pixels[pixels.width / 2, pixels.height / 3]
        assertTrue("$reason should render $expected, got $sample", sample.matches(expected))
    }

    private fun setUpModern(
        catalog: CatalogRow,
        enriched: State<Map<String, MetaPreview>> = mutableStateOf(emptyMap()),
        direction: LayoutDirection = LayoutDirection.Ltr,
        secondRow: CatalogRow? = null,
        heroTrailers: Boolean = false,
        onPreloadAdjacentItem: (MetaPreview) -> Unit = {},
        onTrailerRequested: (String) -> Unit = {}
    ) {
        displayedCatalog = mutableStateOf(catalog)
        val enriching = mutableStateOf<String?>(null)
        val failed = mutableStateOf(emptySet<String>())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val focusState = remember { HomeScreenFocusState() }
            val current = displayedCatalog.value
            val catalogs = remember(current, secondRow) { listOfNotNull(current, secondRow) }
            val presentation = remember(catalogs) {
                val rows = catalogs.mapIndexed { index, source ->
                    HeroCarouselRow(
                        key = source.catalogId, title = source.catalogName, globalRowIndex = index,
                        items = source.items.map { buildCatalogItem(it, source, false, it.id) }.asStable()
                    )
                }
                ModernHomePresentationState(rows.asStable(), buildCarouselRowLookups(rows))
            }
            val uiState = remember(catalogs, wideOnFocus.value) {
                HomeUiState(
                    isLoading = false, catalogRows = catalogs, homeRows = catalogs.map { HomeRow.Catalog(it) },
                    focusedPosterBackdropExpandEnabled = wideOnFocus.value, focusedPosterBackdropExpandDelaySeconds = 10,
                    focusedPosterBackdropTrailerEnabled = heroTrailers,
                    focusedPosterBackdropTrailerPlaybackTarget = FocusedPosterTrailerPlaybackTarget.HERO_MEDIA,
                    posterCardWidthDp = 88, posterCardHeightDp = 132, posterLabelsEnabled = false
                )
            }
            val shelfEntry = remember { FocusRequester() }
            val sidebarHasFocus = remember { mutableStateOf(false) }
            composeView = LocalView.current
            BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                val config = Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = 960
                    screenHeightDp = 540
                }
                CompositionLocalProvider(
                    LocalDensity provides Density(constraints.maxWidth / 960f),
                    LocalConfiguration provides config,
                    LocalContentFocusRequester provides shelfEntry,
                    LocalSidebarExpanded provides sidebarHasFocus.value,
                    LocalLayoutDirection provides direction
                ) {
                    NuvioTheme {
                        ModernHomeContent(
                            uiState = uiState, modernPresentation = presentation, focusState = focusState,
                            enrichingItemId = enriching, enrichedPreviews = enriched, onPreloadAdjacentItem = onPreloadAdjacentItem,
                            failedEnrichmentIds = failed, onNavigateToDetail = { _, _, _ -> },
                            onContinueWatchingClick = {}, onRequestTrailerPreview = { id, _, _, _ -> onTrailerRequested(id) },
                            onLoadMoreCatalog = { _, _, _ -> }, onRemoveContinueWatching = { _, _, _, _ -> },
                            onSaveFocusState = { _, _, _, _, _, _, _, _ -> }
                        )
                        if (secondRow != null) {
                            Box(Modifier.width(24.dp).fillMaxHeight().testTag("sidebar")
                                .onFocusChanged { sidebarHasFocus.value = it.isFocused }
                                .focusProperties { right = shelfEntry }.focusable())
                        }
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

    private fun awaitCatalogFocus() {
        val focusedCards = compose.onAllNodes(isFocused() and hasClickAction())
        repeat(60) {
            if (focusedCards.fetchSemanticsNodes().isNotEmpty()) return
            compose.mainClock.advanceTimeByFrame()
        }
        focusedCard().assertIsFocused()
    }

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

    private fun setUpRow(
        catalog: CatalogRow,
        viewportWidth: Dp? = null,
        direction: LayoutDirection = LayoutDirection.Ltr
    ): List<CardBounds> {
        displayedCatalog = mutableStateOf(catalog)
        val outside = FocusRequester()
        val entry = FocusRequester()
        compose.setContent {
            composeView = LocalView.current
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                CompositionLocalProvider(
                    LocalDensity provides Density(constraints.maxWidth / 960f),
                    LocalLayoutDirection provides direction
                ) {
                    NuvioTheme {
                        Column {
                            Box(Modifier.size(48.dp).testTag("outside").focusRequester(outside)
                                .focusProperties { down = entry }.focusable())
                            listState = rememberLazyListState()
                            CatalogRowSection(
                                catalogRow = displayedCatalog.value, onItemClick = { _, _, _ -> },
                                modifier = viewportWidth?.let { Modifier.width(it) } ?: Modifier,
                                listState = listState, entryFocusRequester = entry, upFocusRequester = outside,
                                onItemFocused = { focusedIndex = it }, slideExpandedPoster = true,
                                focusedPosterBackdropExpandEnabled = wideOnFocus.value, focusedPosterBackdropExpandDelaySeconds = 10,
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
