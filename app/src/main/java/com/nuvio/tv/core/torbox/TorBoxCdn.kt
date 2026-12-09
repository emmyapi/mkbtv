package com.nuvio.tv.core.torbox

import com.nuvio.tv.core.player.isHouseholdGuardBase
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.InputStream

internal const val TORBOX_CDN_AUTO = "auto"
internal const val TORBOX_HOME_ADDON_ID = "local.mkb.torboxhome"

private val regionCode = Regex("[a-z]{4}")
// TorBox Help Center, article 13181686 (official delivery domains); matches guard.py.
private val deliveryDomains = listOf(
    "torbox.app", "tb-cdn.cx", "tb-cdn.io", "tb-cdn.pw", "tb-cdn.sh", "tb-cdn.st", "tb-cdn.to", "tb-cdn.earth"
)
private val json = Json { ignoreUnknownKeys = true }

/** One entry from TorBox's public speed test list. */
internal data class TorBoxCdnServer(
    val region: String,
    val name: String,
    val testUrl: HttpUrl,
    val closest: Boolean
)

/** The account CDN as reported by the TorBox Home guard. `selection` is null when TorBox stores an unknown value. */
internal data class TorBoxCdnState(
    val selection: String?,
    val torboxValue: String?,
    val allowed: List<String>
)

internal sealed interface TorBoxCdnMeasurement {
    data class Measured(val bytes: Long, val mbitPerSecond: Double, val firstByteMs: Long) : TorBoxCdnMeasurement
    data object Failed : TorBoxCdnMeasurement
}

/** Bounded download budget for one server; the short test file is 100 MB. */
internal data class TorBoxCdnBudget(
    val maxBytes: Long = 25L * 1000 * 1000,
    val maxDurationMs: Long = 4_500L
)

/**
 * Regions worth testing from the household in Denmark: Europe plus TorBox's two global CDNs
 * (BunnyCDN and Cloudflare). Servers on other continents are always slower here.
 */
internal val NEARBY_TORBOX_CDN_REGIONS = setOf("weur", "neur", "ceur", "seur", "nord", "slav", "hare", "erth")

internal fun List<TorBoxCdnServer>.nearby(): List<TorBoxCdnServer> = filter { it.region in NEARBY_TORBOX_CDN_REGIONS }

internal fun List<Addon>.torBoxHomeBase(): HttpUrl? {
    val addon = singleOrNull { it.enabled && it.id == TORBOX_HOME_ADDON_ID && it.displayName == HOUSEHOLD_ADDON }
        ?: return null
    val base = addon.baseUrl.trimEnd('/').toHttpUrlOrNull() ?: return null
    if (base.query != null || !base.isHouseholdGuardBase()) return null
    return base
}

internal fun HttpUrl.torBoxCdnEndpoint(): HttpUrl = newBuilder().addPathSegment("cdn").build()

internal fun HttpUrl.isTorBoxDelivery(): Boolean =
    isHttps && username.isEmpty() && password.isEmpty() && port == 443 &&
        deliveryDomains.any { host == it || host.endsWith(".$it") }

/** Parses `GET /v1/api/speedtest`. Keeps one HTTPS TorBox delivery URL per region, in TorBox's order. */
internal fun parseTorBoxSpeedtest(body: String): List<TorBoxCdnServer> {
    val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return emptyList()
    if ((root["success"] as? JsonPrimitive)?.booleanOrNull != true) return emptyList()
    val rows = root["data"] as? JsonArray ?: return emptyList()
    val servers = LinkedHashMap<String, TorBoxCdnServer>()
    for (row in rows) {
        val item = row as? JsonObject ?: continue
        val region = item.string("region")?.takeIf { regionCode.matches(it) } ?: continue
        val url = item.string("url")?.toHttpUrlOrNull()?.takeIf { it.isTorBoxDelivery() } ?: continue
        val closest = (item["closest"] as? JsonPrimitive)?.booleanOrNull == true
        servers.putIfAbsent(region, TorBoxCdnServer(region, item.string("name").orEmpty(), url, closest))
    }
    return servers.values.toList()
}

internal fun parseTorBoxCdnState(body: String): TorBoxCdnState? {
    val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
    val selection = root["selection"] as? JsonPrimitive ?: return null
    if (selection !is JsonNull && !selection.isString) return null
    val allowed = (root["allowed"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        ?: return null
    return TorBoxCdnState(
        selection = selection.contentOrNull?.takeIf { it == TORBOX_CDN_AUTO || regionCode.matches(it) },
        torboxValue = root.string("torbox_value"),
        allowed = allowed
    )
}

internal fun parseTorBoxGuardError(body: String): String? =
    (runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject)?.string("error")?.take(200)

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun mbitPerSecond(bytes: Long, elapsedNanos: Long): Double =
    if (bytes <= 0 || elapsedNanos <= 0) 0.0 else bytes * 8.0 / elapsedNanos * 1_000.0

/**
 * Reads [input] until the budget is spent and reports throughput after the first byte,
 * so connection setup is reported separately as time to first byte.
 */
internal fun measureTorBoxDownload(
    input: InputStream,
    requestStartNanos: Long,
    budget: TorBoxCdnBudget,
    nanoTime: () -> Long = System::nanoTime,
    isActive: () -> Boolean = { true }
): TorBoxCdnMeasurement {
    val buffer = ByteArray(64 * 1024)
    val first = input.read(buffer)
    if (first <= 0) return TorBoxCdnMeasurement.Failed
    val firstByte = nanoTime()
    val deadline = requestStartNanos + budget.maxDurationMs * 1_000_000
    var total = first.toLong()
    var now = firstByte
    while (total < budget.maxBytes && now < deadline && isActive()) {
        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), budget.maxBytes - total).toInt())
        now = nanoTime()
        if (read < 0) break
        total += read
    }
    val transfer = now - firstByte
    // A server that delivered everything in one read cannot be timed meaningfully.
    if (transfer <= 0 || total <= first) return TorBoxCdnMeasurement.Failed
    return TorBoxCdnMeasurement.Measured(
        bytes = total,
        mbitPerSecond = mbitPerSecond(total - first, transfer),
        firstByteMs = (firstByte - requestStartNanos) / 1_000_000
    )
}

internal fun Map<String, TorBoxCdnMeasurement>.fastestRegion(): String? =
    entries.mapNotNull { (region, result) -> (result as? TorBoxCdnMeasurement.Measured)?.let { region to it } }
        .maxByOrNull { it.second.mbitPerSecond }
        ?.first

/** Known TorBox regions, keyed by the speed test `region` code. Unknown codes fall back to the code itself. */
internal enum class TorBoxCdnRegion(val code: String) {
    WNAM("wnam"), ENAM("enam"), CNAM("cnam"), SNAM("snam"), ECAN("ecan"), LATM("latm"),
    APAC("apac"), SOCE("soce"), INDI("indi"), JAPN("japn"),
    WEUR("weur"), NEUR("neur"), CEUR("ceur"), SEUR("seur"), NORD("nord"), SLAV("slav"),
    SAFR("safr"), MEAS("meas"), HARE("hare"), ERTH("erth");

    companion object {
        fun of(code: String): TorBoxCdnRegion? = entries.firstOrNull { it.code == code }
    }
}
