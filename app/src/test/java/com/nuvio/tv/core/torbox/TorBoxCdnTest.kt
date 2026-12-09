package com.nuvio.tv.core.torbox

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class TorBoxCdnTest {
    // Shape of the public speed test list, trimmed from a live response.
    private val speedtest = """
        {"success":true,"error":null,"detail":"ok","data":[
          {"region":"weur","name":"store-068","domain":"https://store-068.weur.tb-cdn.st","path":"/dld/100MB.bin","url":"https://store-068.weur.tb-cdn.st/dld/100MB.bin","closest":true,"coordinates":{"lat":52.374,"lng":4.8897}},
          {"region":"hare","name":"bunnycdn","url":"https://nexus.hare.tb-cdn.earth/dld/100MB.bin","closest":false},
          {"region":"erth","name":"cloudflare","url":"https://nexus.erth.tb-cdn.earth/dld/100MB.bin","closest":false},
          {"region":"weur","name":"duplicate","url":"https://store-001.weur.tb-cdn.st/dld/100MB.bin","closest":false},
          {"region":"evil","name":"x","url":"https://example.com/100MB.bin","closest":false},
          {"region":"plain","name":"x","url":"http://nexus.plain.tb-cdn.st/dld/100MB.bin"},
          {"region":"WEUR","name":"x","url":"https://a.weur.tb-cdn.st/x"},
          "junk"
        ]}
    """.trimIndent()

    @Test fun speedtestKeepsOneTorBoxHttpsServerPerRegionInOrder() {
        val servers = parseTorBoxSpeedtest(speedtest)
        assertEquals(listOf("weur", "hare", "erth"), servers.map { it.region })
        assertEquals("store-068", servers[0].name)
        assertTrue(servers[0].closest)
        assertEquals(listOf(true, false, false), servers.map { it.closest })
        assertEquals(emptyList<TorBoxCdnServer>(), parseTorBoxSpeedtest("""{"success":false,"data":[]}"""))
        assertEquals(emptyList<TorBoxCdnServer>(), parseTorBoxSpeedtest("not json"))
    }

    @Test fun deliveryHostsMustBeExactTorBoxDomains() {
        assertTrue("https://nexus.erth.tb-cdn.earth/x".toHttpUrl().isTorBoxDelivery())
        for (url in listOf(
            "https://tb-cdn.st.example.com/x", "https://eviltb-cdn.st/x", "http://a.tb-cdn.st/x",
            "https://a.tb-cdn.st:8443/x", "https://user@a.tb-cdn.st/x"
        )) assertTrue(url, !url.toHttpUrl().isTorBoxDelivery())
    }

    @Test fun guardStateAndErrorsParse() {
        assertEquals(
            TorBoxCdnState("hare", "hare", listOf("auto", "hare")),
            parseTorBoxCdnState("""{"selection":"hare","torbox_value":"hare","allowed":["auto","hare"]}""")
        )
        assertEquals(
            TorBoxCdnState(null, "mystery", listOf("auto")),
            parseTorBoxCdnState("""{"selection":null,"torbox_value":"mystery","allowed":["auto"]}""")
        )
        assertNull(parseTorBoxCdnState("""{"error":"x"}"""))
        assertNull(parseTorBoxCdnState("""{"selection":3,"allowed":[]}"""))
        assertEquals("TorBox did not confirm the CDN change",
            parseTorBoxGuardError("""{"selection":"weur","error":"TorBox did not confirm the CDN change"}"""))
        assertNull(parseTorBoxGuardError("<html>"))
    }

    @Test fun onlyTheEnabledPrivateTorBoxHomeAddonProvidesTheGuard() {
        fun addon(id: String = TORBOX_HOME_ADDON_ID, name: String = HOUSEHOLD_ADDON, url: String = "http://192.168.1.5:4301/key", enabled: Boolean = true) =
            Addon(id = id, name = name, version = "1", description = null, logo = null, baseUrl = url,
                catalogs = emptyList(), types = emptyList(), resources = emptyList(), enabled = enabled)
        val base = listOf(addon(), addon(id = "other", name = "Other")).torBoxHomeBase()
        assertEquals("http://192.168.1.5:4301/key/cdn", base?.torBoxCdnEndpoint().toString())
        assertEquals("http://192.168.1.5:4301/key/cdn", listOf(addon(url = "http://192.168.1.5:4301/key/")).torBoxHomeBase()?.torBoxCdnEndpoint().toString())
        assertNull(listOf(addon(enabled = false)).torBoxHomeBase())
        assertNull(listOf(addon(name = "TorBox")).torBoxHomeBase())
        assertNull(listOf(addon(url = "http://8.8.8.8:4301/key")).torBoxHomeBase())
        assertNull(listOf(addon(url = "http://192.168.1.5:4301/")).torBoxHomeBase())
        assertNull(listOf(addon(url = "http://192.168.1.5:4301/key?x=1")).torBoxHomeBase())
        assertNull(listOf(addon(), addon()).torBoxHomeBase())
        assertNull(emptyList<Addon>().torBoxHomeBase())
    }

    /** Each read advances a fake clock by [nanosPerRead]. */
    private class TimedStream(private val total: Long, private val chunk: Int) : InputStream() {
        var served = 0L
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (served >= total) return -1
            val n = minOf(len.toLong(), chunk.toLong(), total - served).toInt()
            served += n
            return n
        }
    }

    @Test fun speedCountsBytesAfterTheFirstReadAgainstTransferTime() {
        assertEquals(80.0, mbitPerSecond(10_000_000, 1_000_000_000), 1e-9)
        assertEquals(0.0, mbitPerSecond(0, 1), 0.0)
        var now = 0L
        val stream = TimedStream(total = 100_000_000, chunk = 10_000)
        // TTFB 50 ms, then 1 ms per 10 kB read = 80 Mbit/s.
        val clock = { now += if (now == 0L) 50_000_000 else 1_000_000; now }
        val result = measureTorBoxDownload(stream, 0, TorBoxCdnBudget(maxBytes = 1_000_000, maxDurationMs = 10_000), clock)
        result as TorBoxCdnMeasurement.Measured
        assertEquals(1_000_000L, result.bytes)
        assertEquals(1_000_000L, stream.served)
        assertEquals(50L, result.firstByteMs)
        assertEquals(80.0, result.mbitPerSecond, 1e-6)
    }

    @Test fun timeBudgetIncludesFirstByteAndStopsASlowServer() {
        var now = 0L
        val stream = TimedStream(total = 100_000_000, chunk = 1_000)
        val clock = { now += 100_000_000; now }
        val result = measureTorBoxDownload(stream, 0, TorBoxCdnBudget(maxBytes = 25_000_000, maxDurationMs = 1_000), clock)
        result as TorBoxCdnMeasurement.Measured
        assertEquals(10_000L, stream.served)
        assertTrue(result.mbitPerSecond > 0)
    }

    @Test fun emptyOrSingleReadBodiesAndCancellationFail() {
        assertEquals(TorBoxCdnMeasurement.Failed, measureTorBoxDownload(ByteArrayInputStream(ByteArray(0)), 0, TorBoxCdnBudget()))
        var now = 0L
        assertEquals(
            TorBoxCdnMeasurement.Failed,
            measureTorBoxDownload(ByteArrayInputStream(ByteArray(100)), 0, TorBoxCdnBudget(), { ++now })
        )
        assertEquals(
            TorBoxCdnMeasurement.Failed,
            measureTorBoxDownload(TimedStream(1_000_000, 1_000), 0, TorBoxCdnBudget(), { ++now }, isActive = { false })
        )
    }

    @Test fun fastestIgnoresFailures() {
        val results = mapOf(
            "weur" to TorBoxCdnMeasurement.Measured(1, 120.0, 30),
            "hare" to TorBoxCdnMeasurement.Measured(1, 310.5, 80),
            "erth" to TorBoxCdnMeasurement.Failed
        )
        assertEquals("hare", results.fastestRegion())
        assertNull(mapOf("erth" to TorBoxCdnMeasurement.Failed).fastestRegion())
    }

    @Test fun nearbyKeepsEuropeAndTheGlobalCdnsInTorBoxOrder() {
        val url = "https://nexus.x.tb-cdn.st/dld/100MB.bin".toHttpUrl()
        val all = listOf("wnam", "weur", "apac", "hare", "nord", "japn", "erth", "neur", "ceur", "zafr")
            .map { TorBoxCdnServer(it, it, url, closest = false) }
        assertEquals(listOf("weur", "hare", "nord", "erth", "neur", "ceur"), all.nearby().map { it.region })
    }

    @Test fun clientListsOnlyNearbyServers() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"success":true,"data":[
                {"region":"wnam","url":"https://a.wnam.tb-cdn.st/dld/100MB.bin"},
                {"region":"weur","url":"https://a.weur.tb-cdn.st/dld/100MB.bin"},
                {"region":"japn","url":"https://a.japn.tb-cdn.st/dld/100MB.bin"}]}"""))
            server.enqueue(MockResponse().setBody("""{"success":true,"data":[
                {"region":"wnam","url":"https://a.wnam.tb-cdn.st/dld/100MB.bin"}]}"""))
            val client = TorBoxCdnClient(OkHttpClient(), server.url("/speedtest"))
            assertEquals(listOf("weur"), client.servers().map { it.region })
            assertThrows(TorBoxCdnException::class.java) { kotlinx.coroutines.runBlocking { client.servers() } }
        }
    }

    @Test fun clientPostsOnlyTheSelectionAndSurfacesGuardErrors() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"selection":"erth","torbox_value":"erth","allowed":["auto","erth"]}"""))
            server.enqueue(MockResponse().setResponseCode(502).setBody("""{"selection":"weur","error":"TorBox did not confirm the CDN change"}"""))
            server.enqueue(MockResponse().setBody("""{"selection":"weur","torbox_value":"weur","allowed":["auto"]}"""))
            val client = TorBoxCdnClient(OkHttpClient(), server.url("/speedtest"))
            val guard = server.url("/key")
            assertEquals("erth", client.select(guard, "erth").selection)
            val sent = server.takeRequest()
            assertEquals("POST", sent.method)
            assertEquals("/key/cdn", sent.path)
            assertTrue(sent.getHeader("Content-Type")!!.startsWith("application/json"))
            assertEquals("""{"selection":"erth"}""", sent.body.readUtf8())
            val error = assertThrows(TorBoxCdnException::class.java) { kotlinx.coroutines.runBlocking { client.select(guard, "hare") } }
            assertEquals("TorBox did not confirm the CDN change", error.message)
            assertEquals("weur", client.state(guard).selection)
            server.takeRequest()
            assertEquals("GET", server.takeRequest().method)
        }
    }
}
