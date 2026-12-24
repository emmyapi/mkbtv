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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Stable
internal class PosterExpansionSlot(
    val key: String,
    internal val rowListState: LazyListState?
) {
    var index: Int = -1
        internal set
    var extraWidthPx by mutableIntStateOf(0)
        internal set
    var showsBackdrop by mutableStateOf(false)
        internal set
    // Vertical moves uncover the wide artwork instead of blending it with the poster.
    var opensAsWindow by mutableStateOf(false)
        private set
    internal var openExtraPx = 0

    // Both styles look the same on a fully open card, and a closed one has yet to show either.
    // In between, a change would make the artwork jump.
    internal fun styleTransfer(asWindow: Boolean) {
        if (extraWidthPx == 0 || extraWidthPx == openExtraPx) opensAsWindow = asWindow
    }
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
    private val itemKeys = mutableMapOf<LazyListState?, List<String>>()
    private var listState: LazyListState? = null
    private var alignment: PosterRowAlignment? = null
    val positionsViewport: Boolean get() = alignment != null
    private var focused: PosterExpansionSlot? = null
    private var focusedExtraPx = 0
    private var activeRow: LazyListState? = null
    private var animation: Job? = null
    private val participants = mutableListOf<PosterExpansionSlot>()

    // A LazyRow can recycle and recompose an outgoing poster during a quick reversal.
    fun slotFor(key: String, rowListState: LazyListState? = null): PosterExpansionSlot =
        participants.firstOrNull { it.key == key && it.rowListState === rowListState }
            ?: PosterExpansionSlot(key, rowListState)

    fun updateItemKeys(keys: List<String>, rowListState: LazyListState? = null) {
        val previousKeys = itemKeys[rowListState].orEmpty()
        if (previousKeys === keys) return
        val countChanged = keys.size != previousKeys.size
        itemKeys[rowListState] = keys
        var moved = false
        for (slot in participants.filter { it.rowListState === rowListState }) {
            if (keys.getOrNull(slot.index) != slot.key) {
                slot.index = keys.indexOf(slot.key)
                moved = true
            }
        }
        val receiver = focused?.takeIf { it.rowListState === rowListState } ?: return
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
        val entersRow = activeRow !== slot.rowListState
        activeRow = slot.rowListState
        if (focused === slot && focusedExtraPx == width && listState === list) return
        listState = list
        val measured = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == slot.key }?.index
        val keys = itemKeys[slot.rowListState].orEmpty()
        slot.index = if (measured != null && keys.getOrNull(measured) == slot.key) measured
            else keys.indexOf(slot.key)
        focused = slot
        focusedExtraPx = width
        isOpen = true
        transfer(slot, width, asWindow = entersRow)
    }

    fun isOpenIn(rowListState: LazyListState): Boolean =
        isOpen && focused?.rowListState === rowListState

    /** Focus is on a card in [rowListState] that keeps its width. */
    fun focusFixedCard(rowListState: LazyListState) {
        activeRow = rowListState
        if (focused?.rowListState === rowListState) clear()
    }

    /** Focus left [rowListState]. The next row can already have received it. */
    fun leaveRow(rowListState: LazyListState) {
        if (activeRow === rowListState) activeRow = null
        if (focused?.rowListState === rowListState) close(asWindow = true)
    }

    fun clear() = close(asWindow = false)

    private fun close(asWindow: Boolean) {
        listState = null
        focused = null
        if (!isOpen) return
        isOpen = false
        transfer(null, 0, asWindow)
    }

    fun release(slot: PosterExpansionSlot) {
        if (focused === slot) clear()
    }

    private fun transfer(receiver: PosterExpansionSlot?, targetPx: Int, asWindow: Boolean) {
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
        participants.forEach { it.styleTransfer(asWindow) }
        receiver?.openExtraPx = targetPx

        // Retarget from the last *displayed* pixel widths, including a partially
        // open third poster if the user changed direction between frames.
        val donors = participants.filter { it !== receiver }
        val startingWidths = IntArray(donors.size) { donors[it].extraWidthPx }
        val donorPixels = startingWidths.sum()
        val startPx = donorPixels + (receiver?.extraWidthPx ?: 0)
        if (donors.isEmpty() && startPx == targetPx) return
        alignment = if (receiver != null) listState?.let {
            PosterRowAlignment.capture(
                it,
                receiver,
                donors.filter { donor -> donor.rowListState === receiver.rowListState },
                targetPx
            )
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
