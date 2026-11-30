package com.nuvio.tv.ui.screens.home

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.FocusRequester
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import kotlinx.coroutines.flow.first
import kotlin.math.abs

@Composable
internal fun CatalogPagePrefetch(state: LazyListState, itemCount: Int, nextSkip: Int, revision: Long? = null, onLoad: () -> Unit) {
    val load by rememberUpdatedState(onLoad)
    LaunchedEffect(state, itemCount, nextSkip, revision) {
        snapshotFlow {
            val lastVisible = state.layoutInfo.visibleItemsInfo.lastOrNull()?.index
            lastVisible != null && lastVisible >= itemCount - 4
        }.collect { nearEnd -> if (nearEnd) load() }
    }
}

// Keep one forward press at the end of a seasonal window while its verified replacement loads.
@Composable
internal fun seasonalTailNavigation(
    occurrence: String,
    revision: Long?,
    hasMore: Boolean,
    keys: List<String>,
    focusedKey: () -> String?,
    state: LazyListState,
    onAdvance: () -> Unit,
    requester: (Int) -> FocusRequester?,
    onFocused: (Int) -> Unit
): Modifier {
    var pressedWindow by remember(occurrence) { mutableStateOf<List<String>?>(null) }
    var lastRequest by remember(occurrence, revision) { mutableLongStateOf(-1500L) }
    val forward = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Key.DirectionLeft else Key.DirectionRight
    val previous = pressedWindow
    LaunchedEffect(previous, revision, keys, hasMore) {
        if (previous == null) return@LaunchedEffect
        if (previous == keys) {
            if (hasMore) {
                lastRequest = SystemClock.elapsedRealtime()
                onAdvance()
            } else pressedWindow = null
            return@LaunchedEffect
        }
        val anchor = nearestSeasonalAnchor(previous, keys, previous.lastIndex)
        if (anchor < 0) {
            pressedWindow = null
            return@LaunchedEffect
        }
        if (keys[anchor] == previous.last() && anchor == keys.lastIndex && hasMore) {
            // Earlier posters moved, but this is still the same last poster. The original
            // press must survive until a successor is present or the source is exhausted.
            pressedWindow = keys
            return@LaunchedEffect
        }
        val index = if (keys[anchor] == previous.last()) (anchor + 1).coerceAtMost(keys.lastIndex) else anchor
        state.requestScrollToItem(index)
        snapshotFlow { state.layoutInfo.visibleItemsInfo.any { it.index == index } }.first { it }
        if (pressedWindow === previous && requester(index)?.requestFocusAfterFrames() == true) onFocused(index)
        pressedWindow = null
    }
    return Modifier.onFocusChanged {
        // Replacing a removed node can temporarily clear focus as the new window is placed.
        if (!it.hasFocus && pressedWindow == keys) pressedWindow = null
    }.onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        if (event.key != forward) {
            pressedWindow = null
            return@onPreviewKeyEvent false
        }
        if (!hasMore || keys.isEmpty() || focusedKey() != keys.last()) return@onPreviewKeyEvent false
        if (pressedWindow == null) pressedWindow = keys
        else if (SystemClock.elapsedRealtime() - lastRequest >= 1500L) {
            lastRequest = SystemClock.elapsedRealtime()
            onAdvance()
        }
        true
    }
}

internal fun nearestSeasonalAnchor(previous: List<String>, current: List<String>, focusedIndex: Int): Int {
    if (current.isEmpty()) return -1
    val positions = current.withIndex().associate { it.value to it.index }
    val nearest = previous.indices.filter { previous[it] in positions }.minByOrNull { abs(it - focusedIndex) }
    return nearest?.let { positions.getValue(previous[it]) } ?: focusedIndex.coerceIn(current.indices)
}
