package com.nuvio.tv.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.size.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.ConcurrentHashMap

/** Synthetic decoded catalog images. Coil and the actual card painters still handle requests and drawing. */
@OptIn(DelicateCoilApi::class)
internal class PosterArtworkFixture(context: Context) : AutoCloseable {
    private val previousLoader = SingletonImageLoader.get(context)
    val sizes = ConcurrentHashMap<String, MutableSet<Size>>()
    val failLastBackdrop = CompletableDeferred<Unit>()
    val releaseColdBackdrop = CompletableDeferred<Unit>()

    private val heldRequests = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    fun holdRequestsFor(name: String) {
        heldRequests.putIfAbsent(name, CompletableDeferred())
    }

    private val cache = MemoryCache.Builder().maxSizeBytes(64L * 1024 * 1024).build()
    private val loader = ImageLoader.Builder(context)
        .memoryCache(cache)
        .interceptorCoroutineContext(Dispatchers.Main.immediate)
        .components {
            add(object : Interceptor {
                override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                    val name = chain.request.data.toString().substringAfterLast('/')
                    sizes.getOrPut(name) { ConcurrentHashMap.newKeySet() }.add(chain.size)
                    heldRequests[name]?.await()
                    if (name == "slow") failLastBackdrop.await()
                    if (name == "cold-success" || name == "pending-portrait") releaseColdBackdrop.await()
                    val color = when (name) {
                        "portrait-0" -> Color.RED
                        "backdrop-0" -> Color.GREEN
                        "enriched-0" -> Color.YELLOW
                        "portrait-1", "pending-portrait" -> Color.BLUE
                        "backdrop-1" -> Color.YELLOW
                        "wide-1" -> Color.MAGENTA
                        "portrait-2" -> Color.CYAN
                        "portrait-3" -> Color.YELLOW
                        "portrait-4", "portrait-5" -> Color.RED
                        "backdrop-4", "enriched-4", "cold-success" -> Color.GREEN
                        else -> return ErrorResult(null, chain.request, IllegalStateException(name))
                    }
                    val portrait = name.startsWith("portrait")
                    val width = if (portrait) 160 else 640
                    val height = if (portrait) 240 else 360
                    val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    image.eraseColor(color)
                    if (name == "wide-1") {
                        // A small detail band reveals whether the full widescreen source is framed.
                        val canvas = Canvas(image)
                        val paint = Paint().apply { this.color = Color.WHITE }
                        repeat(12) { index ->
                            val x = width * (index + 1) / 14f
                            canvas.drawRect(x, height * 0.15f, x + width / 42f, height * 0.25f, paint)
                        }
                    }
                    // Warm portraits are already visible when the viewer starts scrolling.
                    // Wide results go through Coil's decoded-image path.
                    val source = if (portrait) DataSource.MEMORY_CACHE else DataSource.DISK
                    // This interceptor replaces Coil's engine, which also fills the memory cache.
                    val key = chain.request.memoryCacheKey
                    if (!portrait && key != null) {
                        cache[MemoryCache.Key(key, chain.request.memoryCacheKeyExtras)] = MemoryCache.Value(image.asImage())
                    }
                    return SuccessResult(image.asImage(), chain.request, source)
                }
            })
        }
        .build()

    init {
        SingletonImageLoader.setUnsafe(loader)
    }

    override fun close() {
        heldRequests.values.forEach { it.complete(Unit) }
        failLastBackdrop.complete(Unit)
        releaseColdBackdrop.complete(Unit)
        SingletonImageLoader.setUnsafe(previousLoader)
        loader.shutdown()
    }
}
