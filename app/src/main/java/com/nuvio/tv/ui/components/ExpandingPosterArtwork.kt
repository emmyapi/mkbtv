package com.nuvio.tv.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.asPainter
import coil3.compose.rememberAsyncImagePainter
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.nuvio.tv.core.image.CustomPosterFallbackInterceptor
import com.nuvio.tv.core.image.rememberImageRevalidationKey
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.isPlaceholder
import com.nuvio.tv.ui.theme.NuvioTheme

internal data class ExpandedPosterSource(val url: String, val hasTitle: Boolean)

internal data class ExpandedPosterPainter(val painter: Painter?, val hasTitle: Boolean, val isLoading: Boolean)

internal fun MetaPreview.expandedPosterSources(
    alwaysBackdropWithLogo: Boolean,
    enrichedBackground: String? = null
): List<ExpandedPosterSource> {
    // Some providers put the portrait fallback in their background/landscape field.
    fun String?.wideUrl() = this?.takeUnless { it.isBlank() || it.isPlaceholder() || it == poster || it == rawPosterUrl }
    val landscape = landscapePoster.wideUrl()
    return buildList {
        if (!alwaysBackdropWithLogo && landscape != null) add(ExpandedPosterSource(landscape, hasTitle = true))
        background.wideUrl()?.let { add(ExpandedPosterSource(it, hasTitle = false)) }
        enrichedBackground.wideUrl()?.let { add(ExpandedPosterSource(it, hasTitle = false)) }
        if (isEmpty() && landscape != null) add(ExpandedPosterSource(landscape, hasTitle = false))
    }.distinctBy { it.url }
}

@Composable
internal fun rememberPosterImageRequest(
    url: String?,
    widthPx: Int,
    heightPx: Int,
    fallbackUrl: String?,
    crossfade: Boolean = true
): ImageRequest? {
    if (url.isNullOrBlank()) return null
    val context = LocalContext.current
    val version = rememberImageRevalidationKey(url)
    return remember(context, url, widthPx, heightPx, fallbackUrl, version, crossfade) {
        posterImageRequest(context, url, widthPx, heightPx, fallbackUrl, version, crossfade)
    }
}

internal fun posterImageRequest(
    context: android.content.Context, url: String, widthPx: Int, heightPx: Int, fallbackUrl: String?,
    version: Int = 0, crossfade: Boolean = false
): ImageRequest {
    val cacheKey = "${url}_${widthPx}x${heightPx}_v"
    return ImageRequest.Builder(context)
        .data(url)
        .size(widthPx, heightPx)
        .crossfade(crossfade)
        .memoryCacheKey("$cacheKey$version")
        .apply {
            if (version > 0) placeholderMemoryCacheKey("$cacheKey${version - 1}")
            if (!fallbackUrl.isNullOrBlank() && fallbackUrl != url) {
                memoryCacheKeyExtras(mapOf(CustomPosterFallbackInterceptor.FALLBACK_URL_KEY to fallbackUrl))
            }
        }
        .build()
}

// Coil reports even a cached image a frame late, which would show the poster in a card that just opened.
private fun cachedPosterPainter(
    context: android.content.Context, source: ExpandedPosterSource, widthPx: Int, heightPx: Int
): ExpandedPosterPainter? {
    val request = posterImageRequest(context, source.url, widthPx, heightPx, fallbackUrl = null)
    val key = MemoryCache.Key(request.memoryCacheKey ?: return null, request.memoryCacheKeyExtras)
    val image = context.imageLoader.memoryCache?.get(key)?.image ?: return null
    return ExpandedPosterPainter(image.asPainter(context), source.hasTitle, isLoading = false)
}

@Composable
internal fun rememberExpandedPosterPainter(
    sources: List<ExpandedPosterSource>,
    widthPx: Int,
    heightPx: Int
): ExpandedPosterPainter {
    // Adding or replacing a fallback must leave an already prepared primary untouched.
    val context = LocalContext.current
    val displayed = remember { mutableStateOf(cachedPosterPainter(context, sources.first(), widthPx, heightPx)) }
    for (source in sources) {
        val state = key(source.url) {
            val request = rememberPosterImageRequest(source.url, widthPx, heightPx, fallbackUrl = null, crossfade = false)
            val candidate = rememberAsyncImagePainter(model = request, contentScale = ContentScale.Crop)
            candidate.state.collectAsState().value
        }
        if (state is AsyncImagePainter.State.Success) {
            val result = ExpandedPosterPainter(state.painter, source.hasTitle, isLoading = false)
            SideEffect { displayed.value = result }
            return result
        }
        if (state !is AsyncImagePainter.State.Error) {
            return displayed.value ?: ExpandedPosterPainter(null, source.hasTitle, isLoading = true)
        }
    }
    return displayed.value ?: ExpandedPosterPainter(painter = null, hasTitle = false, isLoading = false)
}

@Composable
internal fun rememberPosterArtworkAlpha(
    slot: PosterExpansionSlot?,
    fullExtraWidthPx: Int,
    wide: ExpandedPosterPainter?,
    isFocused: Boolean
): () -> Float {
    if (slot == null || fullExtraWidthPx <= 0) return { 1f }
    if (wide?.isLoading == true) return { 0f }
    val lateReveal = remember(slot, wide != null, wide?.painter != null) {
        // A late result reveals either the bitmap or the title over the portrait fallback.
        // Prepared results follow the card's width from its first growing frame.
        val isAlreadyWide = Snapshot.withoutReadObservation { slot.extraWidthPx > 0 }
        if (wide != null && isAlreadyWide) Animatable(0f) else null
    }
    if (lateReveal != null && isFocused) {
        LaunchedEffect(lateReveal) {
            if (slot.extraWidthPx == 0 || slot.opensAsWindow) lateReveal.snapTo(1f)
            else lateReveal.animateTo(1f, tween(durationMillis = 180))
        }
    }
    return remember(slot, fullExtraWidthPx, lateReveal) {
        {
            if (slot.opensAsWindow) 1f else {
                val widthFraction = (slot.extraWidthPx.toFloat() / fullExtraWidthPx).coerceIn(0f, 1f)
                widthFraction * (lateReveal?.value ?: 1f)
            }
        }
    }
}

internal fun Modifier.posterOverlayAlpha(opacity: () -> Float): Modifier = graphicsLayer {
    alpha = opacity()
    compositingStrategy = CompositingStrategy.ModulateAlpha
}

@Composable
internal fun ExpandingPosterArtwork(
    poster: ImageRequest?,
    portraitTransform: (AsyncImagePainter.State) -> AsyncImagePainter.State,
    wide: Painter?,
    expanded: Boolean,
    wideAlpha: () -> Float,
    posterWidth: Dp?,
    description: String,
    modifier: Modifier = Modifier,
    slot: PosterExpansionSlot? = null
) {
    Box(
        modifier = modifier.fillMaxSize().background(NuvioTheme.colors.BackgroundCard),
        contentAlignment = Alignment.Center
    ) {
        // A compact neighbor can finish preloading without changing its portrait's layout or draw node.
        val portraitSize = if (expanded && posterWidth != null) {
            Modifier.width(posterWidth).fillMaxHeight()
        } else {
            Modifier.fillMaxSize()
        }
        val visibleWide = if (expanded) wide else null
        val portraitModifier = if (visibleWide != null) {
            portraitSize.drawWithContent { if (wideAlpha() < 1f) drawContent() }
        } else portraitSize
        if (poster != null) {
            AsyncImage(model = poster, contentDescription = description, modifier = portraitModifier,
                transform = portraitTransform, contentScale = ContentScale.Crop)
        } else {
            MonochromePosterPlaceholder(modifier = portraitModifier, contentDescription = description)
        }
        if (visibleWide != null) {
            // Pass the blend straight to the bitmap draw, without an offscreen buffer.
            val blended = remember(visibleWide, wideAlpha) {
                object : Painter() {
                    override val intrinsicSize get() = visibleWide.intrinsicSize
                    override fun DrawScope.onDraw() {
                        val opacity = wideAlpha()
                        if (opacity > 0f) with(visibleWide) { draw(size, alpha = opacity) }
                    }
                }
            }
            Image(painter = blended, contentDescription = null, modifier = Modifier.fillMaxSize().posterWindow(slot), contentScale = ContentScale.Crop)
        }
    }
}
