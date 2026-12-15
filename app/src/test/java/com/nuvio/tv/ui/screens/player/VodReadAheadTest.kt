package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class VodReadAheadTest {
    private val mb = 1024L * 1024L
    private val cached = mutableListOf<LongRange>()

    private val cache: Cache = mockk(relaxed = true) {
        every { getCachedLength("key", any(), any()) } answers {
            val position = secondArg<Long>()
            val length = thirdArg<Long>()
            val span = cached.firstOrNull { position in it }
            if (span != null) {
                minOf(span.last + 1 - position, length)
            } else {
                val next = cached.filter { it.first > position }.minOfOrNull { it.first }
                -minOf(length, (next ?: Long.MAX_VALUE) - position)
            }
        }
    }

    private fun readAhead(aheadBytes: Long) = VodReadAhead(
        cache = cache,
        cacheKey = "key",
        uri = mockk<Uri>(relaxed = true),
        upstreamFactory = mockk<DataSource.Factory>(relaxed = true),
        dataSinkFactory = mockk<DataSink.Factory>(relaxed = true),
        aheadBytes = aheadBytes,
        playheadBytes = { 0L },
        playerReadPosition = AtomicLong(0L),
    )

    @Test
    fun startsPastThePlayersOwnDownloadAndCachedData() {
        cached += 0L until 20 * mb
        cached += 24 * mb until 40 * mb
        val range = readAhead(200 * mb).nextRange(playhead = 5 * mb, playerPosition = 20 * mb, length = 4_000 * mb)
        assertEquals(40 * mb to VodReadAhead.CHUNK_BYTES, range)
    }

    @Test
    fun stopsAtTheWindowAndTheEndOfTheFile() {
        cached += 0L until 100 * mb
        assertNull(readAhead(100 * mb).nextRange(playhead = 0L, playerPosition = 10 * mb, length = 4_000 * mb))
        assertEquals(
            100 * mb to 2 * mb,
            readAhead(500 * mb).nextRange(playhead = 0L, playerPosition = 10 * mb, length = 102 * mb)
        )
    }

    @Test
    fun windowIsThreeQuartersOfTheCacheUpToTheCap() {
        assertEquals(240 * mb, VodReadAhead.aheadBytesFor(320 * mb))
        assertEquals(VodReadAhead.MAX_AHEAD_BYTES, VodReadAhead.aheadBytesFor(64_000 * mb))
    }
}
