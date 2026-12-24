package com.nuvio.tv.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth

// Observe the changing width only during measurement. Posters, labels and image
// requests don't need to recompose for an intermediate pixel width.
internal fun Modifier.posterExpansionWidth(baseWidth: Dp, slot: PosterExpansionSlot): Modifier =
    layout { measurable, constraints ->
        val width = constraints.constrainWidth(baseWidth.roundToPx() + slot.extraWidthPx)
        val child = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }

// A window card lays out its wide artwork at the open size, so the growing card uncovers it from
// the middle without scaling or moving it. Logo and title keep their place on the artwork.
internal fun Modifier.posterWindow(slot: PosterExpansionSlot?): Modifier =
    if (slot == null) this else layout { measurable, constraints ->
        val hidden = if (slot.opensAsWindow) (slot.openExtraPx - slot.extraWidthPx).coerceAtLeast(0) else 0
        val width = constraints.maxWidth + hidden
        val child = measurable.measure(
            constraints.copy(minWidth = if (constraints.hasFixedWidth) width else constraints.minWidth, maxWidth = width)
        )
        layout(constraints.constrainWidth(child.width), child.height) { child.placeRelative(-hidden / 2, 0) }
    }
