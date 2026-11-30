package com.nuvio.tv.ui.components

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.math.roundToInt

private fun posterPivot(inset: Float, size: Float, viewport: Float): Float =
    if (size <= viewport) minOf(inset, viewport - size) else inset

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberPosterBringIntoViewSpec(
    startPadding: Dp,
    expansion: PosterRowExpansion?,
    defaultSpec: BringIntoViewSpec = LocalBringIntoViewSpec.current
): BringIntoViewSpec {
    val inset = with(LocalDensity.current) { startPadding.roundToPx().toFloat() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return remember(inset, rtl, expansion, defaultSpec) {
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        object : BringIntoViewSpec {
            override val scrollAnimationSpec: AnimationSpec<Float> = defaultSpec.scrollAnimationSpec

            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                if (expansion?.positionsViewport == true) return 0f
                val leading = if (rtl) containerSize - offset - size else offset
                val distance = leading - posterPivot(inset, abs(size), containerSize)
                return if (rtl) -distance else distance
            }
        }
    }
}

internal class PosterRowAlignment private constructor(
    private val list: LazyListState,
    private val index: Int,
    private val start: Int,
    private val target: Int,
    private val pivot: Int,
    private val needsScroll: Boolean
) {
    fun place(fraction: Float) {
        if (!needsScroll || fraction == 0f) return
        val offset = -(start + (target - start) * fraction).roundToInt()
        if (list.firstVisibleItemIndex != index || list.firstVisibleItemScrollOffset != offset) {
            // Schedule the position for the same measure as the new widths.
            list.requestScrollToItem(index, offset)
        }
    }

    fun followMovedReceiver(newIndex: Int): PosterRowAlignment =
        PosterRowAlignment(list, newIndex, pivot, pivot, pivot, needsScroll = true).also { it.place(1f) }

    fun preserveSurvivingAnchor(keys: List<String>) {
        for (item in list.layoutInfo.visibleItemsInfo) {
            val key = item.key as? String ?: continue
            val newIndex = keys.indexOf(key)
            if (newIndex >= 0) {
                list.requestScrollToItem(newIndex, -item.offset)
                return
            }
        }
    }

    companion object {
        fun capture(
            list: LazyListState,
            receiver: PosterExpansionSlot,
            donors: List<PosterExpansionSlot>,
            targetExtra: Int
        ): PosterRowAlignment? {
            val layout = list.layoutInfo
            val visible = layout.visibleItemsInfo
            val index = receiver.index
            val card = visible.firstOrNull { it.key == receiver.key && it.index == index } ?: return null
            val growth = targetExtra - receiver.extraWidthPx
            val viewport = layout.viewportEndOffset - layout.viewportStartOffset
            val inset = -layout.viewportStartOffset
            val pivot = posterPivot(inset.toFloat(), (card.size + growth).toFloat(), viewport.toFloat()).roundToInt() - inset

            var target = pivot
            // LazyRow offsets increase in item order in both LTR and RTL. Compute
            // the final positions at the current scroll before applying edge clamps.
            val natural = card.offset - donors.sumOf { if (it.index in 0 until index) it.extraWidthPx else 0 }
            visible.lastOrNull()?.takeIf { it.index == layout.totalItemsCount - 1 }?.let { last ->
                val end = last.offset + last.size + growth - donors.sumOf { if (it.index >= 0) it.extraWidthPx else 0 }
                target = maxOf(target, natural - (end - layout.viewportEndOffset + layout.afterContentPadding))
            }
            visible.firstOrNull()?.takeIf { it.index == 0 }?.let { first ->
                target = minOf(target, natural - first.offset)
            }
            // LazyRow normally anchors its first visible item during remeasure.
            // A stationary viewport needs no request when its anchor also stays put.
            val first = list.firstVisibleItemIndex
            val anchorShift = (if (index < first) growth else 0) -
                donors.sumOf { if (it.index in 0 until first) it.extraWidthPx else 0 }
            return PosterRowAlignment(list, index, card.offset, target, pivot, target != natural - anchorShift)
        }
    }
}
