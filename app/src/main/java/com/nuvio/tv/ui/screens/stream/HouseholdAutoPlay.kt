package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.core.player.preferredHouseholdOffers
import android.util.Log
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import com.nuvio.tv.domain.model.Stream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal object HouseholdAutoPlay {
    private const val MAX_ATTEMPTS = 4
    private const val TOTAL_TIMEOUT_MS = 45_000L
    private val signedToken = Regex("[A-Za-z0-9_-]+\\.[0-9a-f]{64}")

    private class ProbeEvents : EventListener() {
        @Volatile var sent = false
            private set

        override fun requestHeadersEnd(call: Call, request: Request) {
            sent = true
        }
    }

    // The app-wide addon client records request URLs and permits redirects.
    // These private capabilities must go directly to the guard, including on debug builds.
    private val http by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .eventListenerFactory { call -> checkNotNull(call.request().tag(ProbeEvents::class.java)) }
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    internal fun guardEndpoint(base: HttpUrl, stream: Stream): HttpUrl? {
        if (stream.householdManualSourceId() == null) return null
        val url = stream.url?.toHttpUrlOrNull() ?: return null
        val parts = base.host.split('.')
        if (parts.size != 4) return null
        val address = parts.map { part ->
            // Require canonical decimal octets; other hostnames would trigger a DNS lookup.
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255 || octet.toString() != part) return null
            octet
        }
        val privateLan = address[0] == 10 || (address[0] == 172 && address[1] in 16..31) ||
            (address[0] == 192 && address[1] == 168)
        if (!privateLan) return null
        if (url.scheme != base.scheme || url.host != base.host || url.port != base.port ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
        val prefix = base.encodedPath.trimEnd('/') + "/play/"
        if (prefix == "/play/" || !url.encodedPath.startsWith(prefix)) return null
        val token = url.encodedPath.removePrefix(prefix)
        return url.takeIf { token.length <= 4096 && signedToken.matches(token) }
    }

    suspend fun forEpisodePlayback(
        first: Stream,
        offers: List<Stream>,
        installedAddons: List<Addon>,
        settings: PlayerSettings,
        currentGroup: String?,
        rememberedId: String?,
        probe: suspend (HttpUrl) -> Int? = { head(it) }
    ): Stream? {
        if (first.addonName != HOUSEHOLD_ADDON) return first
        val modern = offers.any { it.behaviorHints?.nuvioTorrentId != null }
        val preferredGroup = currentGroup.takeIf { !modern && settings.streamAutoPlayPreferBingeGroupForNextEpisode }
        val bingeGroupOnly = settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL
        val addonNames = installedAddons.map { it.displayName }.toSet()
        if (bingeGroupOnly && preferredGroup.isNullOrBlank() &&
            (!modern || (offers.preferredHouseholdOffers().isEmpty() && rememberedId == null))) return null
        val eligibleOffers = (if (modern) offers.ifEmpty { listOf(first) } else listOf(first) + offers).filter {
            it.addonName == HOUSEHOLD_ADDON && when {
                !bingeGroupOnly -> true
                modern -> it.householdMark.priority < 4 || it.householdManualSourceId() == rememberedId
                else -> it.behaviorHints?.bingeGroup == preferredGroup
            }
        }
        val remembered = rememberedId?.let { selectRememberedHouseholdSource(eligibleOffers, it, settings, addonNames) }
        val initial = eligibleOffers.preferredHouseholdOffers().firstOrNull() ?: remembered ?: eligibleOffers.firstOrNull() ?: return null
        return forPlayback(initial, eligibleOffers, installedAddons, settings, preferredGroup, probe)
    }

    suspend fun forPlayback(
        first: Stream,
        offers: List<Stream>,
        installedAddons: List<Addon>,
        settings: PlayerSettings,
        preferredGroup: String?,
        probe: suspend (HttpUrl) -> Int? = { head(it) }
    ): Stream? {
        if (first.addonName != HOUSEHOLD_ADDON) return first
        val guard = installedAddons.singleOrNull {
            it.enabled && it.displayName == HOUSEHOLD_ADDON && it.id == "local.mkb.torboxhome"
        } ?: return null
        val base = guard.baseUrl.toHttpUrlOrNull() ?: return null
        return withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
            verify(first, offers, base, settings, installedAddons.map { it.displayName }.toSet(), preferredGroup, probe)
        }
    }

    internal suspend fun verify(
        first: Stream,
        offers: List<Stream>,
        base: HttpUrl,
        settings: PlayerSettings,
        installedAddonNames: Set<String>,
        preferredGroup: String?,
        probe: suspend (HttpUrl) -> Int?
    ): Stream? {
        val (preferred, rest) = if (preferredGroup != null && offers.none { it.behaviorHints?.nuvioTorrentId != null }) {
            offers.partition { it.behaviorHints?.bingeGroup == preferredGroup }
        } else emptyList<Stream>() to offers
        val candidates = offers.preferredHouseholdOffers().asSequence() + sequenceOf(first) + preferred.asSequence() +
            (if (settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL) emptySequence() else rest.asSequence())
        val seenIds = mutableSetOf<String>()
        val verifiedFiles = mutableSetOf<String>()
        val seenFiles = mutableSetOf<Pair<String, Long>>()
        var attempts = 0
        for (stream in candidates) {
            val id = stream.householdManualSourceId() ?: continue
            val endpoint = guardEndpoint(base, stream) ?: continue
            if (selectRememberedHouseholdSource(listOf(stream), id, settings, installedAddonNames) == null) continue
            if (!seenIds.add(id)) continue
            val hints = stream.behaviorHints
            val filename = hints?.filename
            val size = hints?.videoSize
            if (hints?.nuvioFileId != null) {
                if (!verifiedFiles.add(hints.nuvioFileId)) continue
            } else if (!filename.isNullOrBlank() && size != null && size > 0 && !seenFiles.add(filename to size)) continue

            attempts++
            val status = try {
                probe(endpoint)
            } catch (_: InterruptedIOException) {
                // This HEAD was sent but the guard did not answer in time.
                if (attempts >= MAX_ATTEMPTS) break
                continue
            }
            when (status) {
                302 -> return stream
                409, 410, 503 -> if (attempts >= MAX_ATTEMPTS) break
                else -> break
            }
        }
        return null
    }

    internal suspend fun head(url: HttpUrl, timeoutMs: Long = 20_000L): Int? {
        val events = ProbeEvents()
        val request = Request.Builder().url(url).head().tag(ProbeEvents::class.java, events).build()
        val call = http.newCall(request)
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    if (events.sent && e is InterruptedIOException) continuation.resumeWithException(e)
                    else continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val code = response.use {
                        if (it.code == 302 && it.header("Location")?.toHttpUrlOrNull() == null) null else it.code
                    }
                    Log.i("HouseholdAutoPlay", "HEAD status=${code ?: 0}")
                    if (continuation.isActive) continuation.resume(code)
                }
            })
        }
    }
}
