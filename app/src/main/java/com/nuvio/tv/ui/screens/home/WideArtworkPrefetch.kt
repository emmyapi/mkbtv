package com.nuvio.tv.ui.screens.home

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.isPlaceholder
import com.nuvio.tv.ui.components.ExpandedPosterSource
import com.nuvio.tv.ui.components.expandedPosterSources
import com.nuvio.tv.ui.components.posterImageRequest

private const val WIDE_PREFETCH_DISTANCE = 3

internal val ModernCarouselItem.portraitArtworkUrl: String?
    get() = imageUrl ?: heroPreview.poster ?: heroPreview.backdrop

internal fun ModernCarouselItem.wideArtworkSources(
    alwaysBackdropWithLogo: Boolean,
    enrichedBackground: String?
): List<ExpandedPosterSource> =
    metaPreview?.expandedPosterSources(alwaysBackdropWithLogo, enrichedBackground)
        ?.takeUnless { it.firstOrNull()?.url == portraitArtworkUrl }.orEmpty()

internal data class WideArtworkMetrics(val closed: ModernCatalogCardMetrics, val open: ModernCatalogCardMetrics)

/** Titles that can open next: the landing cards one row away, then the focused row's neighbors. */
internal fun wideArtworkTargets(
    rows: List<HeroCarouselRow>,
    activeRowKey: String?,
    focusedIndex: (String) -> Int
): List<ModernCarouselItem> {
    val active = rows.indexOfFirst { it.key == activeRowKey }
    if (active < 0) return emptyList()
    val landings = listOf(active + 1, active - 1).mapNotNull { index ->
        rows.getOrNull(index)?.let { it.items.list.getOrNull(focusedIndex(it.key)) }
    }
    val items = rows[active].items.list
    val focused = focusedIndex(rows[active].key)
    // The focused card and the ones beside it load their own artwork.
    val neighbors = (2..WIDE_PREFETCH_DISTANCE).flatMap { distance ->
        listOfNotNull(items.getOrNull(focused + distance), items.getOrNull(focused - distance))
    }
    return landings + neighbors
}

internal const val CARD_LOGO_WIDTH_FRACTION = 0.62f
internal const val CARD_LOGO_HEIGHT_FRACTION = 0.34f

internal fun cardLogoRequest(context: Context, url: String, widthPx: Int, heightPx: Int): ImageRequest =
    ImageRequest.Builder(context)
        .data(url)
        .crossfade(true)
        .memoryCacheKey("${url}_${widthPx}x${heightPx}")
        .size(width = widthPx, height = heightPx)
        .build()

private data class WideArtwork(val url: String, val logoUrl: String?, val width: Dp, val height: Dp) {
    fun requests(context: Context, density: Density): List<ImageRequest> = with(density) {
        listOfNotNull(
            posterImageRequest(context, url, width.roundToPx(), height.roundToPx(), fallbackUrl = null),
            logoUrl?.let {
                cardLogoRequest(context, it, (width * CARD_LOGO_WIDTH_FRACTION).roundToPx(), (height * CARD_LOGO_HEIGHT_FRACTION).roundToPx())
            }
        )
    }
}

private fun ModernCarouselItem.wideArtwork(
    metrics: WideArtworkMetrics,
    alwaysBackdropWithLogo: Boolean,
    enriched: MetaPreview?
): WideArtwork? {
    if (metrics.open.width <= metrics.closed.width) return null
    val source = wideArtworkSources(alwaysBackdropWithLogo, enriched?.background).firstOrNull() ?: return null
    val logo = listOf(enriched?.logo, heroPreview.frozenLogoUrl, heroPreview.logo)
        .firstOrNull { !it.isNullOrBlank() && !it.isPlaceholder() }
    return WideArtwork(source.url, logo.takeUnless { source.hasTitle }, metrics.open.width, metrics.open.height)
}

@Composable
internal fun WideArtworkPrefetch(
    targets: () -> List<ModernCarouselItem>,
    metricsOf: (ModernCarouselItem) -> WideArtworkMetrics,
    alwaysBackdropWithLogo: Boolean,
    enrichedPreviews: State<Map<String, MetaPreview>>
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val latestTargets by rememberUpdatedState(targets)
    val latestMetrics by rememberUpdatedState(metricsOf)
    LaunchedEffect(context, density, alwaysBackdropWithLogo) {
        val imageLoader = context.imageLoader
        var requested = emptySet<String>()
        snapshotFlow {
            latestTargets().mapNotNull { item ->
                item.wideArtwork(latestMetrics(item), alwaysBackdropWithLogo, item.metaPreview?.let { enrichedPreviews.value[it.id] })
            }
        }.collect { artwork ->
            val wanted = artwork.flatMap { it.requests(context, density) }.associateBy { it.memoryCacheKey.orEmpty() }
            for ((key, request) in wanted) {
                val isCached = imageLoader.memoryCache?.get(MemoryCache.Key(key, request.memoryCacheKeyExtras)) != null
                if (key !in requested && !isCached) imageLoader.enqueue(request)
            }
            requested = wanted.keys
        }
    }
}
