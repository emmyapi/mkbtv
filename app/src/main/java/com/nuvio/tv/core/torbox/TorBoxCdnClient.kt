package com.nuvio.tv.core.torbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class TorBoxCdnException(message: String) : IOException(message)

/**
 * Network side of the TorBox CDN setting. The guard URL carries the private access key, so these
 * requests use a dedicated client without the app's logging interceptors, proxies or redirects.
 */
@Singleton
class TorBoxCdnClient internal constructor(
    private val http: OkHttpClient,
    private val speedtestUrl: HttpUrl
) {
    @Inject
    constructor() : this(
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .build(),
        "https://api.torbox.app/v1/api/speedtest?test_length=short".toHttpUrl()
    )

    // The guard waits for TorBox before it answers a CDN request.
    private val guardHttp = http.newBuilder().readTimeout(30, TimeUnit.SECONDS).build()

    internal suspend fun servers(): List<TorBoxCdnServer> {
        val request = Request.Builder().url(speedtestUrl).header("Accept", "application/json").build()
        val servers = execute(http, request, timeoutMs = 10_000) { response ->
            if (!response.isSuccessful) throw TorBoxCdnException("HTTP ${response.code}")
            parseTorBoxSpeedtest(response.body.string()).nearby()
        }
        if (servers.isEmpty()) throw TorBoxCdnException("Empty speed test list")
        return servers
    }

    internal suspend fun state(guard: HttpUrl): TorBoxCdnState {
        val request = Request.Builder().url(guard.torBoxCdnEndpoint()).header("Accept", "application/json").build()
        return execute(guardHttp, request, timeoutMs = 20_000) { it.readState() }
    }

    internal suspend fun select(guard: HttpUrl, selection: String): TorBoxCdnState {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("selection", kotlinx.serialization.json.JsonPrimitive(selection))
        }.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(guard.torBoxCdnEndpoint()).post(body).header("Accept", "application/json").build()
        return execute(guardHttp, request, timeoutMs = 40_000) { it.readState() }
            // Remembered delivery links point at the previous CDN.
            .also { com.nuvio.tv.ui.screens.player.TorBoxDeliveryRedirects.clear() }
    }

    /** Downloads part of one server's test file within [budget]. Never throws except for cancellation. */
    internal suspend fun measure(server: TorBoxCdnServer, budget: TorBoxCdnBudget = TorBoxCdnBudget()): TorBoxCdnMeasurement {
        val request = Request.Builder().url(server.testUrl).header("Accept-Encoding", "identity").build()
        val call = http.newCall(request)
        call.timeout().timeout(budget.maxDurationMs + 3_000, TimeUnit.MILLISECONDS)
        val start = System.nanoTime()
        val response = try {
            call.await()
        } catch (_: IOException) {
            return TorBoxCdnMeasurement.Failed
        }
        return withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            try {
                response.use {
                    if (!it.isSuccessful) TorBoxCdnMeasurement.Failed
                    else measureTorBoxDownload(it.body.byteStream(), start, budget, isActive = { context.isActive })
                }
            } catch (_: IOException) {
                TorBoxCdnMeasurement.Failed
            } finally {
                call.cancel()
            }.also { context.ensureActive() }
        }
    }

    private fun Response.readState(): TorBoxCdnState {
        val text = body.string().take(64 * 1024)
        if (!isSuccessful) throw TorBoxCdnException(parseTorBoxGuardError(text) ?: "HTTP $code")
        return parseTorBoxCdnState(text) ?: throw TorBoxCdnException("Unexpected response")
    }

    private suspend fun <T> execute(client: OkHttpClient, request: Request, timeoutMs: Long, read: (Response) -> T): T {
        val call = client.newCall(request)
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        val response = call.await()
        return withContext(Dispatchers.IO) { response.use(read) }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (continuation.isActive) continuation.resume(response) else response.close()
        }
    })
}
