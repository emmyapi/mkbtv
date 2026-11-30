package com.nuvio.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import coil3.compose.AsyncImagePainter

@Composable
internal fun rememberPosterArtworkTransform(
    slot: PosterExpansionSlot?,
    backgroundColor: Color
): (AsyncImagePainter.State) -> AsyncImagePainter.State = remember(slot, backgroundColor) {
    val background = ColorPainter(backgroundColor)
    // The slot belongs to one title. Coil reads its previous image when changing between
    // poster and backdrop, without invalidating composition on a successful load.
    var lastArtwork: Painter = background
    { state: AsyncImagePainter.State ->
        when (state) {
            is AsyncImagePainter.State.Success -> {
                if (slot != null) lastArtwork = state.painter
                state
            }
            is AsyncImagePainter.State.Loading -> state.copy(painter = state.painter ?: lastArtwork)
            is AsyncImagePainter.State.Error -> state.copy(painter = lastArtwork)
            AsyncImagePainter.State.Empty -> state
        }
    }
}
