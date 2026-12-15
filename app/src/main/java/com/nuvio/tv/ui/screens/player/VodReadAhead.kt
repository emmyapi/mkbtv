package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * Downloads the stream ahead of the player into the VOD disk cache.
 *
 * The memory buffer on a 2 GB TV holds only a minute or two of video, which a single network stall
 * of the same length drains. This writer keeps up to [aheadBytes] of the file on disk in front of
 * the playhead, through the same upstream chain as the player, so the player's cache reads continue
 * while the network recovers. It never writes behind the player's own read position, so the two
 * do not download the same bytes, and it stops with the player.
 *
 * The cache locks the whole hole a writer opens, and the player's hole runs to the end of the
 * file. The player's cache source therefore only reads while this writer is active; reading from
 * upstream, it rechecks the cache every 100 KB and switches to the written data once it is there.
 * A read-only cache source never records the file size, so the player's own open reports it
 * through [contentLength].
 */
@OptIn(UnstableApi::class)
internal class VodReadAhead(
    private val cache: Cache,
    private val cacheKey: String,
    private val uri: Uri,
    private val upstreamFactory: DataSource.Factory,
    private val dataSinkFactory: DataSink.Factory,
    private val aheadBytes: Long,
    private val playheadBytes: () -> Long,
    private val playerReadPosition: AtomicLong,
    private val contentLength: AtomicLong,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var stopped = false
    @Volatile private var writer: CacheWriter? = null
    private val bytesWritten = AtomicLong(0L)

    fun start() {
        if (job != null || stopped || aheadBytes < CHUNK_BYTES) return
        Log.i(TAG, "READ_AHEAD: start window=${aheadBytes / MB}MB")
        job = scope.launch { run() }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        scope.cancel()
        job = null
        writer?.cancel()
        writer = null
        if (bytesWritten.get() > 0L) Log.i(TAG, "READ_AHEAD: stop written=${bytesWritten.get() / MB}MB")
    }

    /** The file size once the player's first open has reported it, otherwise -1. */
    fun knownLengthBytes(): Long =
        contentLength.get().takeIf { it > 0L }
            ?: ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))

    private suspend fun run() {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            try {
                val length = knownLengthBytes()
                // Without a known playhead the player's own read position is the nearest known
                // point, a buffer's length further on.
                val playhead = playheadBytes().takeIf { it > 0L } ?: playerReadPosition.get()
                val range = if (length > 0L && playhead >= 0L) {
                    nextRange(playhead, playerReadPosition.get(), length)
                } else {
                    null
                }
                if (range == null) {
                    delay(IDLE_DELAY_MS)
                    continue
                }
                try {
                    fill(range.first, range.second)
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (stopped || !currentCoroutineContext().isActive) return
                    failures += 1
                    Log.w(TAG, "READ_AHEAD: chunk at ${range.first} failed (${e.javaClass.simpleName}); retry #$failures")
                    delay((failures * RETRY_STEP_MS).coerceAtMost(MAX_RETRY_DELAY_MS))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // An uncaught error here would end the app; the cache can recover on its next pass.
                if (stopped) return
                Log.w(TAG, "READ_AHEAD: cache state error (${e.javaClass.simpleName}); retrying")
                delay(MAX_RETRY_DELAY_MS)
            }
        }
    }

    /** The next missing chunk in front of both the playhead and the player's own download. */
    internal fun nextRange(playhead: Long, playerPosition: Long, length: Long): Pair<Long, Long>? {
        val limit = (playhead + aheadBytes).coerceAtMost(length)
        var position = maxOf(playhead, playerPosition + PLAYER_GAP_BYTES)
        while (position < limit) {
            val cached = cache.getCachedLength(cacheKey, position, limit - position)
            if (cached <= 0L) break
            position += cached
        }
        if (position >= limit) return null
        return position to (limit - position).coerceAtMost(CHUNK_BYTES)
    }

    private fun fill(position: Long, length: Long) {
        val source = CacheDataSource(
            cache,
            upstreamFactory.createDataSource(),
            androidx.media3.datasource.FileDataSource(),
            dataSinkFactory.createDataSink(),
            CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
            null,
        )
        val spec = DataSpec.Builder()
            .setUri(uri)
            .setKey(cacheKey)
            .setPosition(position)
            .setLength(length)
            .build()
        val cacheWriter = CacheWriter(source, spec, null) { _, cachedBytes, newBytes ->
            if (newBytes > 0L) bytesWritten.addAndGet(newBytes)
        }
        writer = cacheWriter
        // stop() may have run before this writer was visible to it.
        if (stopped) cacheWriter.cancel()
        try {
            cacheWriter.cache()
        } finally {
            writer = null
        }
    }

    companion object {
        private const val TAG = "PlayerMediaSource"
        private const val MB = 1024L * 1024L
        internal const val CHUNK_BYTES = 8L * MB
        /** Room left for the player's own range, which it holds locked while it downloads. */
        internal const val PLAYER_GAP_BYTES = 4L * MB
        private const val IDLE_DELAY_MS = 1_000L
        private const val RETRY_STEP_MS = 1_000L
        private const val MAX_RETRY_DELAY_MS = 5_000L
        /** No more than this in front, even with a large cache. */
        internal const val MAX_AHEAD_BYTES = 1536L * MB

        /**
         * Ahead window for a cache cap. The cache evicts the least recently used spans once it is
         * full, and written-but-unplayed spans are older than the ones just played, so the window
         * plus what is kept behind the playhead ([retainBehindBytesFor]) must stay below the cap.
         */
        internal fun aheadBytesFor(cacheMaxBytes: Long): Long =
            (cacheMaxBytes * 2L / 3L).coerceAtMost(MAX_AHEAD_BYTES).coerceAtLeast(0L)

        /** Kept behind the playhead for back seeks; the same again is left free below the cap. */
        internal fun retainBehindBytesFor(cacheMaxBytes: Long): Long =
            ((cacheMaxBytes - aheadBytesFor(cacheMaxBytes)) / 2L).coerceAtLeast(0L)
    }
}

/** Records where the player's progressive download currently is, and the file size it learns. */
@OptIn(UnstableApi::class)
internal class ReadPositionTrackingDataSource(
    private val upstream: DataSource,
    private val position: AtomicLong,
    private val contentLength: AtomicLong,
) : DataSource by upstream, androidx.media3.common.ByteBufferDataReader {
    private var current = C.INDEX_UNSET.toLong()

    override fun supportsByteBufferRead(): Boolean =
        upstream is androidx.media3.common.ByteBufferDataReader && upstream.supportsByteBufferRead()

    override fun open(dataSpec: DataSpec): Long {
        val opened = upstream.open(dataSpec)
        current = dataSpec.position
        position.set(current)
        // An open to the end of the file reports what remains of it.
        if (dataSpec.length == C.LENGTH_UNSET.toLong() && opened != C.LENGTH_UNSET.toLong() && opened >= 0L) {
            contentLength.set(dataSpec.position + opened)
        }
        return opened
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        upstream.read(buffer, offset, length).also(::advance)

    override fun read(buffer: java.nio.ByteBuffer, length: Int): Int =
        (upstream as androidx.media3.common.ByteBufferDataReader).read(buffer, length).also(::advance)

    private fun advance(read: Int) {
        if (read > 0 && current >= 0L) {
            current += read
            position.set(current)
        }
    }
}
