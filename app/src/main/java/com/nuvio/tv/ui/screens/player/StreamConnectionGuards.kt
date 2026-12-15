package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private const val TAG = "StreamConnection"

/**
 * Reconnects to a TorBox delivery link without going back through TorBox Home.
 *
 * A TorBox Home play URL answers with a redirect to the account's CDN. Every reconnect during
 * playback used to repeat that lookup, which costs TorBox API calls and took up to 20 s while
 * TorBox was slow. The delivery link is remembered per play URL and used directly until it fails;
 * any failure forgets it and the request goes through TorBox Home again in the same call. A body
 * that stalls or trickles is also forgotten ([ThroughputWatchdogDataSource]), so the reconnect asks
 * TorBox Home for a fresh link instead of returning to the same CDN node.
 */
internal object TorBoxDeliveryRedirects {
    // TorBox Help Center, article 13181686 (official delivery domains), as in TorBox Home.
    private val deliveryDomains = listOf(
        "torbox.app", "tb-cdn.cx", "tb-cdn.io", "tb-cdn.pw", "tb-cdn.sh", "tb-cdn.st", "tb-cdn.to", "tb-cdn.earth"
    )

    /** Kept below the lifetime measured for TorBox links; a failure falls back earlier. */
    internal const val ENTRY_TTL_MS = 2L * 60L * 60L * 1000L

    /** A CDN that has not sent response headers in this time is retried through TorBox Home. */
    internal const val DELIVERY_HEADER_TIMEOUT_MS = 8_000

    private const val MAX_ENTRIES = 64

    private data class Entry(val delivery: HttpUrl, val expiresAtMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    @Volatile
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    fun isDeliveryHost(host: String): Boolean {
        val normalized = host.lowercase()
        return deliveryDomains.any { normalized == it || normalized.endsWith(".$it") }
    }

    fun lookup(original: String): HttpUrl? {
        val entry = entries[original] ?: return null
        if (entry.expiresAtMs <= clock()) {
            entries.remove(original, entry)
            return null
        }
        return entry.delivery
    }

    fun remember(original: String, delivery: HttpUrl) {
        if (entries.size >= MAX_ENTRIES) entries.clear()
        entries[original] = Entry(delivery, clock() + ENTRY_TTL_MS)
    }

    fun forget(original: String) {
        entries.remove(original)
    }

    /** Forgets by a player URI, written the way OkHttp writes the request URL used as the key. */
    fun forgetPlayerUri(uri: String) {
        val key = uri.toHttpUrlOrNull()?.toString() ?: uri
        if (entries.remove(key) != null) Log.w(TAG, "Forgot the remembered TorBox link after a stalled body")
    }

    /** A CDN change makes every remembered link point at the previous CDN. */
    fun clear() {
        entries.clear()
    }

    val interceptor = Interceptor { chain ->
        val request = chain.request()
        val original = request.url.toString()
        val delivery = lookup(original)
        if (delivery != null && request.url != delivery) {
            val direct = request.newBuilder().url(delivery).build()
            val response = try {
                chain.withReadTimeout(DELIVERY_HEADER_TIMEOUT_MS, TimeUnit.MILLISECONDS).proceed(direct)
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                Log.w(TAG, "Remembered TorBox link failed (${e.javaClass.simpleName}); asking TorBox Home again")
                null
            }
            if (response != null) {
                if (response.isSuccessful) return@Interceptor StreamBodyStallTimeout.apply(response)
                Log.w(TAG, "Remembered TorBox link answered ${response.code}; asking TorBox Home again")
                response.close()
            }
            forget(original)
        }
        val response = chain.proceed(request)
        val finalUrl = response.request.url
        if (response.isSuccessful && finalUrl != request.url && isDeliveryHost(finalUrl.host)) {
            remember(original, finalUrl)
        }
        StreamBodyStallTimeout.apply(response)
    }
}

/**
 * Fails a TorBox delivery body read that receives nothing for a few seconds.
 *
 * The client's read timeout (15 s) also covers waiting for response headers, which TorBox Home
 * and addon resolvers can legitimately need. Once a TorBox CDN body is flowing, a connection that
 * stops delivering is dead, and Media3 reopens at the same byte position while keeping its buffer.
 * Other servers, such as a LAN media server that pauses, keep the client's own timeout.
 */
internal object StreamBodyStallTimeout {
    const val BODY_STALL_TIMEOUT_MS = 8_000L

    @Volatile
    internal var timeoutMs = BODY_STALL_TIMEOUT_MS

    fun apply(response: Response): Response {
        if (!response.isSuccessful || !TorBoxDeliveryRedirects.isDeliveryHost(response.request.url.host)) {
            return response
        }
        try {
            response.body?.source()?.timeout()?.timeout(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: IllegalStateException) {
            // A body without a live source has nothing to time out.
        }
        return response
    }
}

/** The connection delivered too little data while the player was waiting for it. */
internal class SlowConnectionException(message: String) : IOException(message)

/**
 * Turns a TorBox CDN connection that still trickles data, but far too slowly to play, into an
 * error, so Media3 reopens it at the same position instead of draining its buffer through it.
 * Either kind of stall also drops the remembered delivery link for the stream.
 *
 * Only time spent blocked in [read] counts: a reader that is not asking for data is not starving.
 * Other servers are passed through unchanged.
 */
@OptIn(UnstableApi::class)
internal class ThroughputWatchdogDataSource(
    private val upstream: DataSource,
    private val nanoTime: () -> Long = System::nanoTime,
) : DataSource by upstream, androidx.media3.common.ByteBufferDataReader {

    private var blockedNs = 0L
    private var bytes = 0L
    private var watching = false
    private var playerUri: String? = null

    override fun supportsByteBufferRead(): Boolean =
        upstream is androidx.media3.common.ByteBufferDataReader && upstream.supportsByteBufferRead()

    override fun open(dataSpec: DataSpec): Long {
        blockedNs = 0L
        bytes = 0L
        val opened = upstream.open(dataSpec)
        playerUri = dataSpec.uri.toString()
        watching = upstream.uri?.host?.let(TorBoxDeliveryRedirects::isDeliveryHost) == true
        return opened
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!watching) return upstream.read(buffer, offset, length)
        val started = nanoTime()
        val read = guarded { upstream.read(buffer, offset, length) }
        record(started, read)
        return read
    }

    override fun read(buffer: java.nio.ByteBuffer, length: Int): Int {
        val reader = upstream as androidx.media3.common.ByteBufferDataReader
        if (!watching) return reader.read(buffer, length)
        val started = nanoTime()
        val read = guarded { reader.read(buffer, length) }
        record(started, read)
        return read
    }

    private inline fun guarded(read: () -> Int): Int = try {
        read()
    } catch (e: IOException) {
        if (e is InterruptedIOException || e.cause is InterruptedIOException) forgetLink()
        throw e
    }

    private fun forgetLink() {
        playerUri?.let(TorBoxDeliveryRedirects::forgetPlayerUri)
    }

    private fun record(startedNs: Long, read: Int) {
        blockedNs += (nanoTime() - startedNs).coerceAtLeast(0L)
        if (read > 0) bytes += read
        if (blockedNs < WINDOW_NS) return
        val bitsPerSecond = bytes * 8.0 * 1_000_000_000.0 / blockedNs
        blockedNs = 0L
        bytes = 0L
        if (bitsPerSecond < MIN_BITS_PER_SECOND) {
            val message = "Connection delivered %.1f Mbit/s while the player waited; reconnecting"
                .format(bitsPerSecond / 1_000_000.0)
            Log.w(TAG, message)
            forgetLink()
            throw SlowConnectionException(message)
        }
    }

    companion object {
        internal const val WINDOW_NS = 8_000_000_000L
        internal const val MIN_BITS_PER_SECOND = 3_000_000.0
    }
}

@OptIn(UnstableApi::class)
internal class ThroughputWatchdogDataSourceFactory(
    private val upstream: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = ThroughputWatchdogDataSource(upstream.createDataSource())
}
