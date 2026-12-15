package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/** Runs the read-ahead against Media3's real cache, with the player reading as in playback. */
@Suppress("DEPRECATION")
class VodReadAheadCacheTest {
    private val mb = 1024 * 1024
    private val data = ByteArray(40 * mb) { (it * 31 + it / 4096).toByte() }
    private val uri = mockk<Uri>(relaxed = true)
    private lateinit var directory: File
    private lateinit var cache: SimpleCache
    private val upstreamOpens = AtomicLong()
    private val cachedBytesRead = AtomicLong()

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("read-ahead").toFile()
        cache = SimpleCache(directory, NoOpCacheEvictor())
        // Cached spans are read through a file URI.
        mockkStatic(Uri::class)
        every { Uri.fromFile(any()) } answers {
            val file = firstArg<File>()
            mockk<Uri>(relaxed = true) { every { path } returns file.path }
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Uri::class)
        cache.release()
        directory.deleteRecursively()
    }

    private val network = DataSource.Factory {
        upstreamOpens.incrementAndGet()
        ByteArrayDataSource(data)
    }

    private fun spec(position: Long) = DataSpec.Builder()
        .setUri(uri)
        .setKey(KEY)
        .setPosition(position)
        .setLength(C.LENGTH_UNSET.toLong())
        .build()

    @Test
    fun writerFillsAheadAndThePlayerReadsItFromDisk() {
        val playerPosition = AtomicLong(-1L)
        val contentLength = AtomicLong(-1L)
        // The player's cache source only reads while the read-ahead writes, as in playback.
        val player = ReadPositionTrackingDataSource(
            CacheDataSource(
                cache,
                network.createDataSource(),
                FileDataSource(),
                null,
                CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
                object : CacheDataSource.EventListener {
                    override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                        this@VodReadAheadCacheTest.cachedBytesRead.addAndGet(cachedBytesRead)
                    }
                    override fun onCacheIgnored(reason: Int) = Unit
                },
            ),
            playerPosition,
            contentLength,
        )
        val readAhead = VodReadAhead(
            cache = cache,
            cacheKey = KEY,
            uri = uri,
            upstreamFactory = network,
            dataSinkFactory = CacheDataSink.Factory().setCache(cache),
            aheadBytes = 24L * mb,
            playheadBytes = { 0L },
            playerReadPosition = playerPosition,
            contentLength = contentLength,
        )
        try {
            assertEquals(data.size.toLong(), player.open(spec(0L)))
            val played = ByteArray(30 * mb)
            readFully(player, played, 0, mb)
            assertEquals(data.size.toLong(), contentLength.get())

            readAhead.start()
            val deadline = System.currentTimeMillis() + 20_000L
            // From the player's position plus its gap to the end of the window.
            while (cache.getCachedLength(KEY, 5L * mb, 20L * mb) < 20L * mb && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertEquals(20L * mb, cache.getCachedLength(KEY, 5L * mb, 20L * mb))
            assertEquals(0L, cache.getCachedLength(KEY, 0L, mb.toLong()).coerceAtLeast(0L))

            readFully(player, played, mb, played.size - mb)
            assertArrayEquals(data.copyOf(played.size), played)
        } finally {
            readAhead.stop()
            // The cache source reports what it read from disk when it closes.
            player.close()
        }
        assertTrue("The player must switch to the written data", cachedBytesRead.get() >= 15L * mb)
    }

    private fun readFully(source: DataSource, target: ByteArray, offset: Int, length: Int) {
        var done = 0
        while (done < length) {
            // Extractors read in small pieces, which is when the cache source checks for new data.
            val read = source.read(target, offset + done, minOf(length - done, 64 * 1024))
            check(read != C.RESULT_END_OF_INPUT) { "Unexpected end of input" }
            done += read
        }
    }

    private companion object {
        const val KEY = "title"
    }
}
