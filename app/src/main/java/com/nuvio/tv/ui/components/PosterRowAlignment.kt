package com.nuvio.tv.ui.components

import androidx.compose.foundation.lazy.LazyListState

/** Keep the focus scroll's pivot (or its natural end clamp) through the next width measurement. */
internal fun LazyListState.keepPosterPivot(index: Int, nextWidth: Int) {
    if (isScrollInProgress) return
    val layout = layoutInfo
    val card = layout.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val viewportWidth = layout.viewportEndOffset - layout.viewportStartOffset
    // Item offsets start at the row's leading padding in both layout directions.
    fun pivot(width: Int) = if (width <= viewportWidth) minOf(0, layout.viewportEndOffset - width) else 0

    val distance = card.offset - pivot(card.size)
    if ((distance > 0 && canScrollForward) || (distance < 0 && canScrollBackward)) return
    // The native focus scroll has already reached the pivot or run out of content. LazyRow
    // clamps this request against the *new* widths during the same measure that draws them.
    val nextOffset = -pivot(nextWidth)
    if (firstVisibleItemIndex != index || firstVisibleItemScrollOffset != nextOffset) {
        requestScrollToItem(index, nextOffset)
    }
}
