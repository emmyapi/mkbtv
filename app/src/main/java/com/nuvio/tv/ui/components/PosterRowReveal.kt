package com.nuvio.tv.ui.components

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/** Reveal a growing poster that was fully visible when the initial focus scroll finished. */
@Composable
internal fun RevealExpandingPoster(
    listState: LazyListState,
    index: Int,
    slot: PosterExpansionSlot,
    expandedWidthPx: Int,
    isFocused: () -> Boolean
) {
    val currentFocus = rememberUpdatedState(isFocused)
    LaunchedEffect(listState, index, slot, expandedWidthPx) {
        snapshotFlow { if (listState.isScrollInProgress) null else listState.layoutInfo }
            .filterNotNull()
            .first { layout ->
                if (!currentFocus.value()) return@first true
                val card = layout.visibleItemsInfo.firstOrNull { it.index == index } ?: return@first false
                val distance = posterRevealDistance(
                    (card.offset - layout.viewportStartOffset).toFloat(),
                    card.size.toFloat(),
                    (layout.viewportEndOffset - layout.viewportStartOffset).toFloat()
                )
                // The card supplies the animation. Apply just this frame's measured overflow.
                if (distance != 0f) listState.scrollBy(distance)
                card.size == expandedWidthPx
            }
    }
}
