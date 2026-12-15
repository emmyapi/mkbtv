package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        contentLength = AtomicLong(-1L),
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
    fun windowAndRetainedPartLeaveRoomBelowTheCap() {
        assertEquals(200 * mb, VodReadAhead.aheadBytesFor(300 * mb))
        assertEquals(50 * mb, VodReadAhead.retainBehindBytesFor(300 * mb))
        assertEquals(VodReadAhead.MAX_AHEAD_BYTES, VodReadAhead.aheadBytesFor(64_000 * mb))
        for (cap in listOf(64 * mb, 317 * mb, 2_048 * mb, 64_000 * mb)) {
            // The trim runs in steps of up to half the retained part.
            val retained = VodReadAhead.retainBehindBytesFor(cap)
            assertTrue(VodReadAhead.aheadBytesFor(cap) + retained + retained / 2 < cap)
        }
    }

    @Test
    fun playersOpenToTheEndReportsTheFileSize() {
        val upstream = mockk<DataSource>(relaxed = true) {
            every { open(any()) } returns 900L
        }
        val position = AtomicLong(-1L)
        val length = AtomicLong(-1L)
        val source = ReadPositionTrackingDataSource(upstream, position, length)
        val uri = mockk<Uri>(relaxed = true)
        source.open(DataSpec.Builder().setUri(uri).setPosition(100L).setLength(50L).build())
        assertEquals(-1L, length.get())
        source.open(DataSpec.Builder().setUri(uri).setPosition(100L).setLength(C.LENGTH_UNSET.toLong()).build())
        assertEquals(1_000L, length.get())
        assertEquals(100L, position.get())
    }
}
