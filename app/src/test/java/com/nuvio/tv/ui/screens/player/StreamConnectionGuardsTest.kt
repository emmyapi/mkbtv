package com.nuvio.tv.ui.screens.player

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import io.mockk.every
import io.mockk.mockk
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class StreamConnectionGuardsTest {

    private val server = MockWebServer()
    private val deliveryHost = "nexus-1.weur.tb-cdn.st"
    @Volatile private var deliveryStatus = 200
    @Volatile private var redirectTo: String? = null
    @Volatile private var slowBody = false

    private val client by lazy {
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname == deliveryHost) listOf(InetAddress.getByName("127.0.0.1")) else Dns.SYSTEM.lookup(hostname)
            })
            .addInterceptor(TorBoxDeliveryRedirects.interceptor)
            .build()
    }

    @Before
    fun setUp() {
        TorBoxDeliveryRedirects.clear()
        redirectTo = "http://$deliveryHost:${'$'}PORT/file"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/play" -> MockResponse().setResponseCode(302)
                    .setHeader("Location", redirectTo!!.replace("${'$'}PORT", server.port.toString()))
                "/file", "/other" -> if (deliveryStatus != 200) {
                    MockResponse().setResponseCode(deliveryStatus)
                } else if (slowBody) {
                    MockResponse().setBody("x".repeat(4096)).throttleBody(1024, 2, TimeUnit.SECONDS)
                } else {
                    MockResponse().setBody("video")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        TorBoxDeliveryRedirects.clear()
        StreamBodyStallTimeout.timeoutMs = StreamBodyStallTimeout.BODY_STALL_TIMEOUT_MS
    }

    private fun get(path: String): String = client.newCall(
        Request.Builder().url(server.url(path)).build()
    ).execute().use { it.body!!.string() }

    private fun paths(): List<String> = List(server.requestCount) { server.takeRequest().path!! }

    @Test
    fun reconnectGoesStraightToTheRememberedDeliveryLink() {
        assertEquals("video", get("/play"))
        assertEquals("video", get("/play"))
        assertEquals(listOf("/play", "/file", "/file"), paths())
    }

    @Test
    fun failingDeliveryLinkFallsBackThroughTorBoxHomeInTheSameCall() {
        get("/play")
        deliveryStatus = 410
        val code = client.newCall(Request.Builder().url(server.url("/play")).build()).execute().use { it.code }
        assertEquals(410, code)
        assertEquals(listOf("/play", "/file", "/file", "/play", "/file"), paths())
        assertEquals(null, TorBoxDeliveryRedirects.lookup(server.url("/play").toString()))
    }

    @Test
    fun redirectsOutsideTorBoxAreNotRemembered() {
        redirectTo = "http://127.0.0.1:${'$'}PORT/other"
        get("/play")
        get("/play")
        assertEquals(listOf("/play", "/other", "/play", "/other"), paths())
    }

    @Test
    fun cdnChangeForgetsRememberedLinks() {
        get("/play")
        TorBoxDeliveryRedirects.clear()
        get("/play")
        assertEquals(listOf("/play", "/file", "/play", "/file"), paths())
    }

    @Test
    fun deliveryBodyThatStopsArrivingTimesOut() {
        StreamBodyStallTimeout.timeoutMs = 300L
        slowBody = true
        try {
            get("/play")
            fail("A stalled body must time out")
        } catch (expected: SocketTimeoutException) {
        }
    }

    @Test
    fun deliveryHostsAreTorBoxDomainsOnly() {
        assertTrue(TorBoxDeliveryRedirects.isDeliveryHost("nexus.erth.tb-cdn.earth"))
        assertTrue(TorBoxDeliveryRedirects.isDeliveryHost("store-1.torbox.app"))
        assertFalse(TorBoxDeliveryRedirects.isDeliveryHost("tb-cdn.st.example.com"))
        assertFalse(TorBoxDeliveryRedirects.isDeliveryHost("192.168.10.102"))
    }

    @Test
    fun rememberedLinksExpire() {
        var now = 1_000L
        TorBoxDeliveryRedirects.clock = { now }
        try {
            val delivery = server.url("/file")
            TorBoxDeliveryRedirects.remember("http://guard/play/a", delivery)
            assertEquals(delivery, TorBoxDeliveryRedirects.lookup("http://guard/play/a"))
            now += TorBoxDeliveryRedirects.ENTRY_TTL_MS
            assertEquals(null, TorBoxDeliveryRedirects.lookup("http://guard/play/a"))
        } finally {
            TorBoxDeliveryRedirects.clock = { android.os.SystemClock.elapsedRealtime() }
        }
    }

    private fun upstream(bytesPerRead: Int, host: String = deliveryHost): DataSource = mockk(relaxed = true) {
        every { open(any()) } returns -1L
        every { uri } returns mockk<android.net.Uri> { every { this@mockk.host } returns host }
        every { read(any<ByteArray>(), any(), any()) } returns bytesPerRead
    }

    private fun playSpec(): DataSpec = DataSpec.Builder().setUri(mockk<android.net.Uri>(relaxed = true) {
        every { this@mockk.toString() } returns "http://192.168.10.102:4301/access/play/token"
    }).build()

    @Test
    fun starvedConnectionIsFailedAfterEightBlockedSeconds() {
        var now = 0L
        TorBoxDeliveryRedirects.remember("http://192.168.10.102:4301/access/play/token", server.url("/file"))
        val source = ThroughputWatchdogDataSource(upstream(1_000)) { now.also { now += 1_000_000_000L } }
        source.open(playSpec())
        val buffer = ByteArray(65_536)
        try {
            repeat(20) { source.read(buffer, 0, buffer.size) }
            fail("A connection delivering kilobits per second must be failed")
        } catch (expected: SlowConnectionException) {
        }
        // The reconnect asks TorBox Home for a new link instead of the same CDN node.
        assertEquals(null, TorBoxDeliveryRedirects.lookup("http://192.168.10.102:4301/access/play/token"))
    }

    @Test
    fun stalledBodyForgetsTheRememberedLink() {
        TorBoxDeliveryRedirects.remember("http://192.168.10.102:4301/access/play/token", server.url("/file"))
        val stalled = mockk<DataSource>(relaxed = true) {
            every { open(any()) } returns -1L
            every { uri } returns mockk<android.net.Uri> { every { host } returns deliveryHost }
            every { read(any<ByteArray>(), any(), any()) } throws SocketTimeoutException("timeout")
        }
        val source = ThroughputWatchdogDataSource(stalled)
        source.open(playSpec())
        try {
            source.read(ByteArray(16), 0, 16)
            fail("The timeout must reach the player")
        } catch (expected: SocketTimeoutException) {
        }
        assertEquals(null, TorBoxDeliveryRedirects.lookup("http://192.168.10.102:4301/access/play/token"))
    }

    @Test
    fun otherServersAreNotWatched() {
        var now = 0L
        val source = ThroughputWatchdogDataSource(upstream(1_000, host = "192.168.10.50")) { now.also { now += 1_000_000_000L } }
        source.open(playSpec())
        val buffer = ByteArray(65_536)
        repeat(20) { source.read(buffer, 0, buffer.size) }
    }

    @Test
    fun bodyOutsideTorBoxKeepsTheClientTimeout() {
        StreamBodyStallTimeout.timeoutMs = 300L
        slowBody = true
        redirectTo = "http://127.0.0.1:${'$'}PORT/other"
        assertEquals("x".repeat(4096), get("/play"))
    }

    @Test
    fun healthyConnectionIsLeftAlone() {
        var now = 0L
        // 1 MB per blocked second is 8 Mbit/s.
        val source = ThroughputWatchdogDataSource(upstream(1_000_000)) { now.also { now += 500_000_000L } }
        source.open(playSpec())
        val buffer = ByteArray(65_536)
        repeat(100) { source.read(buffer, 0, buffer.size) }
    }

    @Test
    fun twoLongStallsInTenMinutesSwitchOnceInHalfAnHour() {
        val stalls = ArrayDeque<Long>()
        assertFalse(stalls.recordLongStall(0L, lastSwitchAtMs = 0L))
        assertTrue(stalls.recordLongStall(9 * 60_000L, lastSwitchAtMs = 0L))
        stalls.clear()
        assertFalse(stalls.recordLongStall(10 * 60_000L, lastSwitchAtMs = 9 * 60_000L))
        assertFalse(stalls.recordLongStall(11 * 60_000L, lastSwitchAtMs = 9 * 60_000L))
        val later = ArrayDeque<Long>()
        assertFalse(later.recordLongStall(0L, 0L))
        assertFalse(later.recordLongStall(11 * 60_000L, 0L))
    }

    @Test
    fun stallsMoveBetweenAutoAndBunnyAndKeepAChosenRegion() {
        assertEquals("hare", nextTorBoxCdnAfterStalls("auto"))
        assertEquals("auto", nextTorBoxCdnAfterStalls("hare"))
        assertEquals(null, nextTorBoxCdnAfterStalls("weur"))
        assertEquals(null, nextTorBoxCdnAfterStalls(null))
    }

    @Test
    fun bufferingRightAfterASeekIsNotAStall() {
        assertTrue(isSeekRebuffer(rebufferStartedAtMs = 10_500L, lastSeekAtMs = 10_000L))
        assertFalse(isSeekRebuffer(rebufferStartedAtMs = 20_000L, lastSeekAtMs = 10_000L))
        assertFalse(isSeekRebuffer(rebufferStartedAtMs = 20_000L, lastSeekAtMs = 0L))
    }
}
