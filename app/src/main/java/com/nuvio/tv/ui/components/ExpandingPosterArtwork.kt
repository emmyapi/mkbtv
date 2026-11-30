package com.nuvio.tv.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.nuvio.tv.core.image.CustomPosterFallbackInterceptor
import com.nuvio.tv.core.image.rememberImageRevalidationKey
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.isPlaceholder
import com.nuvio.tv.ui.theme.NuvioTheme

internal data class ExpandedPosterSource(val url: String, val hasTitle: Boolean)

internal data class ExpandedPosterPainter(val painter: AsyncImagePainter, val hasTitle: Boolean)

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
        val cacheKey = "${url}_${widthPx}x${heightPx}_v"
        ImageRequest.Builder(context)
            .data(url)
            .size(widthPx, heightPx)
            .crossfade(crossfade)
            .memoryCacheKey("${cacheKey}$version")
            .apply {
                if (version > 0) placeholderMemoryCacheKey("${cacheKey}${version - 1}")
                if (!fallbackUrl.isNullOrBlank() && fallbackUrl != url) {
                    memoryCacheKeyExtras(mapOf(CustomPosterFallbackInterceptor.FALLBACK_URL_KEY to fallbackUrl))
                }
            }
            .build()
    }
}

@Composable
internal fun rememberExpandedPosterPainter(
    sources: List<ExpandedPosterSource>,
    widthPx: Int,
    heightPx: Int
): ExpandedPosterPainter? {
    // Adding or replacing a fallback must leave an already prepared primary untouched.
    for (source in sources) {
        val painter = key(source.url) {
            val request = rememberPosterImageRequest(source.url, widthPx, heightPx, fallbackUrl = null, crossfade = false)
            val candidate = rememberAsyncImagePainter(model = request, contentScale = ContentScale.Crop)
            if (candidate.state.collectAsState().value is AsyncImagePainter.State.Error) null else candidate
        }
        if (painter != null) return ExpandedPosterPainter(painter, source.hasTitle)
    }
    return null
}

@Composable
internal fun ExpandingPosterArtwork(
    poster: ImageRequest?,
    wide: AsyncImagePainter?,
    expanded: Boolean,
    posterWidth: Dp,
    description: String,
    modifier: Modifier = Modifier
) {
    val wideState = if (expanded) wide?.state?.collectAsState() else null
    Box(
        modifier = modifier.fillMaxSize().background(NuvioTheme.colors.BackgroundCard),
        contentAlignment = Alignment.Center
    ) {
        // Keep the title's portrait ready for collapse, at its normal aspect ratio on a cold miss.
        val portraitModifier = Modifier.width(posterWidth).fillMaxHeight().drawWithContent {
            if (wideState?.value !is AsyncImagePainter.State.Success) drawContent()
        }
        if (poster != null) {
            AsyncImage(model = poster, contentDescription = description, modifier = portraitModifier, contentScale = ContentScale.Crop)
        } else {
            MonochromePosterPlaceholder(modifier = portraitModifier, contentDescription = description)
        }
        // Draw even on the painter's first frame: a Coil memory hit can already paint in Empty state.
        if (expanded && wide != null) {
            Image(painter = wide, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}
