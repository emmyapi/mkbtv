package com.nuvio.tv.ui.components

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Stable
internal class PosterExpansionSlot(val key: String) {
    var index: Int = -1
        internal set
    var extraWidthPx by mutableIntStateOf(0)
        internal set
    var showsBackdrop by mutableStateOf(false)
        internal set
}

@Composable
internal fun rememberPosterRowExpansion(): PosterRowExpansion {
    val scope = rememberCoroutineScope()
    return remember(scope) { PosterRowExpansion(scope) }
}

@Stable
internal class PosterRowExpansion(private val scope: CoroutineScope) {
    var isOpen by mutableStateOf(false)
        private set
    private var itemKeys: List<String> = emptyList()
    private var listState: LazyListState? = null
    private var alignment: PosterRowAlignment? = null
    val positionsViewport: Boolean get() = alignment != null
    private var focused: PosterExpansionSlot? = null
    private var focusedExtraPx = 0
    private var animation: Job? = null
    private val participants = mutableListOf<PosterExpansionSlot>()

    // A LazyRow can recycle and recompose an outgoing poster during a quick reversal.
    fun slotFor(key: String): PosterExpansionSlot =
        participants.firstOrNull { it.key == key } ?: PosterExpansionSlot(key)

    fun updateItemKeys(keys: List<String>) {
        if (itemKeys === keys) return
        val countChanged = keys.size != itemKeys.size
        itemKeys = keys
        var moved = false
        for (slot in participants) {
            if (keys.getOrNull(slot.index) != slot.key) {
                slot.index = keys.indexOf(slot.key)
                moved = true
            }
        }
        val receiver = focused ?: return
        if (keys.getOrNull(receiver.index) != receiver.key) receiver.index = keys.indexOf(receiver.key)
        val viewport = alignment ?: return
        if (!moved && !countChanged) return
        if (receiver.index < 0) {
            viewport.preserveSurvivingAnchor(keys)
            clear()
        } else {
            // A catalog update can land after this frame's placement request and
            // before its measure. Replace the pending numeric index immediately.
            alignment = viewport.followMovedReceiver(receiver.index)
        }
    }

    fun focus(slot: PosterExpansionSlot, extraWidthPx: Int, list: LazyListState) {
        val width = extraWidthPx.coerceAtLeast(0)
        if (focused === slot && focusedExtraPx == width && listState === list) return
        listState = list
        val measured = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == slot.key }?.index
        slot.index = if (measured != null && itemKeys.getOrNull(measured) == slot.key) measured
            else itemKeys.indexOf(slot.key)
        focused = slot
        focusedExtraPx = width
        if (isOpen) transfer(slot, width)
    }

    // A delayed callback can open only the card that still owns focus.
    fun open(slot: PosterExpansionSlot) {
        if (focused !== slot || isOpen) return
        isOpen = true
        transfer(slot, focusedExtraPx)
    }

    fun clear() {
        listState = null
        focused = null
        if (!isOpen) return
        isOpen = false
        transfer(null, 0)
    }

    fun release(slot: PosterExpansionSlot) {
        if (focused === slot) clear()
    }

    private fun transfer(receiver: PosterExpansionSlot?, targetPx: Int) {
        animation?.cancel()
        alignment = null
        participants.removeAll { slot ->
            if (slot.extraWidthPx == 0 && slot !== receiver) {
                slot.showsBackdrop = false
                true
            } else false
        }
        if (receiver != null) {
            receiver.showsBackdrop = true
            if (receiver !in participants) participants.add(receiver)
        }

        // Retarget from the last *displayed* pixel widths, including a partially
        // open third poster if the user changed direction between frames.
        val donors = participants.filter { it !== receiver }
        val startingWidths = IntArray(donors.size) { donors[it].extraWidthPx }
        val donorPixels = startingWidths.sum()
        val startPx = donorPixels + (receiver?.extraWidthPx ?: 0)
        if (donors.isEmpty() && startPx == targetPx) return
        alignment = if (receiver != null) listState?.let {
            PosterRowAlignment.capture(it, receiver, donors, targetPx)
        } else null
        animation = scope.launch {
            animate(0f, 1f, animationSpec = tween(220, easing = LinearOutSlowInEasing)) { fraction, _ ->
                val retained = 1f - fraction
                val totalPx = if (startPx == targetPx) startPx
                    else (startPx * retained + targetPx * fraction).roundToInt()
                var remainingPx = (donorPixels * retained).roundToInt()
                receiver?.extraWidthPx = totalPx - remainingPx
                // Split the remaining integer budget proportionally. As it drops
                // by one pixel, each share and the remainder can only stay or shrink.
                var remainingWeight = donorPixels
                for (i in donors.indices) {
                    val weight = startingWidths[i]
                    val share = (remainingPx.toDouble() * weight / remainingWeight).roundToInt()
                    donors[i].extraWidthPx = share
                    remainingPx -= share
                    remainingWeight -= weight
                }
                alignment?.place(fraction)
            }
            alignment = null
            donors.forEach { it.showsBackdrop = false }
            participants.removeAll(donors)
        }
    }
}

// Observe the changing width only during measurement. Posters, labels and image
// requests don't need to recompose for an intermediate pixel width.
internal fun Modifier.posterExpansionWidth(baseWidth: Dp, slot: PosterExpansionSlot): Modifier =
    layout { measurable, constraints ->
        val width = constraints.constrainWidth(baseWidth.roundToPx() + slot.extraWidthPx)
        val child = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }
