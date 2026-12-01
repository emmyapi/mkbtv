package com.nuvio.tv.core.sync

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.nuvio.tv.data.local.SearchHistoryDataStore
import com.nuvio.tv.data.local.TraktSettingsDataStore
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.repository.DiscoverSearchApi
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

@Singleton
class HouseholdProfileSync @Inject constructor(
    private val api: DiscoverSearchApi,
    private val outbox: HouseholdProfileOutbox,
    private val progress: WatchProgressPreferences,
    private val watched: WatchedItemsPreferences,
    private val searches: SearchHistoryDataStore,
    private val settings: TraktSettingsDataStore
) {
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writes = Mutex()
    private val sourceRevisions = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicLong>()
    internal fun sourceRevision(profile: Int): Long = sourceRevisions[profile]?.get() ?: 0L

    /** The callback outlives player teardown. Acquire the lock in callback order before suspending for disk. */
    private fun enqueue(block: suspend () -> Unit) {
        if (outbox.enabled) scope.launch(start = CoroutineStart.UNDISPATCHED) { writes.withLock { block() } }
    }

    internal fun checkpoint(profile: Int, media: HouseholdMedia, sample: MeasuredPlayback) =
        enqueue { outbox.checkpoint(profile, media, sample) }

    fun confirmSource(profile: Int, media: HouseholdMedia, source: HouseholdSource, sessionId: String? = null) {
        if (!outbox.enabled || !source.isValid()) return
        enqueue { outbox.source(profile, media, source, sessionId) }
        sourceRevisions.computeIfAbsent(profile) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()
    }

    suspend fun sources(profile: Int, media: HouseholdMedia): HouseholdSources {
        if (!outbox.enabled) return HouseholdSources()
        writes.withLock { /* A just-confirmed source must be visible to subsequent searches. */ }
        return try {
            withTimeoutOrNull(1_500) {
                val response = api.profileState(profile, profileBody(profile, "media" to media))
                response["resumableViewingId"]?.takeUnless(JsonElement::isJsonNull)?.asString?.let {
                    outbox.serverViewing(profile, media, it)
                }
                outbox.cacheSources(profile, media, gson.fromJson(response, HouseholdSources::class.java))
            } ?: outbox.sources(profile, media)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            outbox.sources(profile, media)
        }
    }

    suspend fun observeForeground() {
        if (!outbox.enabled) return
        api.nativeLibraryProfile.collectLatest { profile ->
            if (profile == null) return@collectLatest
            var retryMs = 2_000L
            while (true) {
                try {
                    drain(profile)
                    reconcilePrivateValues(profile)
                    pullState(profile)
                    retryMs = 2_000L
                    withTimeoutOrNull(30_000) { outbox.pending(profile).first { it.isNotEmpty() } }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Profile URLs are credentials. Keep HTTP exceptions and private payloads off logs.
                    delay(retryMs)
                    retryMs = (retryMs * 2).coerceAtMost(120_000L)
                }
            }
        }
    }

    private suspend fun drain(profile: Int) {
        val pending = outbox.pending(profile).first()
        val (changes, records) = pending.partition { it.key.name.startsWith("out|change|") }
        for (page in changes.chunked(200)) {
            val result = api.profileState(profile, profileBody(profile, "changes" to page.map { it.body }))
            if (result["applied"]?.asInt == null) throw IOException("Missing profile state acknowledgement")
            outbox.acknowledge(profile, page)
        }
        val ordered = records.sortedWith(compareBy<PendingProfileValue> { !it.key.name.startsWith("out|session|") }
            .thenBy { it.body["source"]?.asJsonObject?.get("at")?.asLong ?: 0L })
        for (record in ordered) {
            val body = record.body
            val result = api.profileState(profile, body)
            val sent = body["playback"]?.asJsonObject?.get("sequence")?.asInt
            if (sent != null && (result["acknowledgedSequence"]?.asInt ?: 0) < sent)
                throw IOException("Missing playback acknowledgement")
            outbox.acknowledge(profile, listOf(record))
        }
    }

    private suspend fun reconcilePrivateValues(profile: Int) {
        val reply = api.profileState(profile, profileBody(profile, "privateValues" to true))
        val recent = reply["recentSearches"]?.takeUnless(JsonElement::isJsonNull)?.asJsonObject
        val remoteAt = recent?.get("at")?.asLong ?: 0L
        val (at, queries) = searches.profileSearches(profile)
        if (at > remoteAt) outbox.recent(profile, at, queries)
        if (recent != null && remoteAt > at)
            searches.applyProfileSearches(profile, remoteAt, recent["queries"].asJsonArray.map { it.asString })

        val remote = reply.getAsJsonArray("hidden").associate { row ->
            val field = row.asJsonObject
            field["media"].asJsonObject["id"].asString to (field["at"].asLong to field["value"].asBoolean)
        }
        val local = settings.profileHidden(profile)
        val changes = local.mapNotNull { (id, value) ->
            if (value.first <= (remote[id]?.first ?: 0L)) return@mapNotNull null
            val media = HouseholdMedia.from("series", id, null, null) ?: return@mapNotNull null
            ProfileChange(media, "hidden", value.first, "manual", JsonPrimitive(value.second))
        }
        outbox.changes(profile, changes)
        settings.applyProfileHidden(profile, remote.filter { (id, value) -> value.first > (local[id]?.first ?: 0L) })
    }

    private suspend fun pullState(profile: Int) {
        var cursor = outbox.cursor(profile)
        while (true) {
            val reply = api.profileState(profile, profileBody(profile, "readState" to mapOf("after" to cursor, "limit" to 200)))
            val next = reply["cursor"].asLong
            val rows = reply["changes"].asJsonArray.map { it.asJsonObject }
            if (rows.isNotEmpty() && next <= cursor) throw IOException("Invalid profile cursor")
            applyState(profile, rows)
            if (next > cursor) outbox.advance(profile, next)
            if (!reply["hasMore"].asBoolean) return
            if (next <= cursor) throw IOException("Invalid profile continuation")
            cursor = next
        }
    }

    private suspend fun applyState(profile: Int, rows: List<JsonObject>) {
        if (rows.isEmpty()) return
        val progressRows = mutableMapOf<String, WatchProgress?>()
        val watchedRows = mutableMapOf<Triple<String, Int?, Int?>, WatchedItem?>()
        val progressDeleteTimes = mutableMapOf<String, Long>()
        val watchedTimes = mutableMapOf<Triple<String, Int?, Int?>, Long>()
        for (row in rows) {
            val identity = gson.fromJson(row["media"], HouseholdMedia::class.java)
            val media = HouseholdMedia.from(identity.type, identity.id, identity.season, identity.episode) ?: continue
            val value = row["value"]?.takeUnless(JsonElement::isJsonNull)
            val at = row["at"].asLong
            when (row["field"].asString) {
                "progress" -> {
                    val item = value?.asJsonObject
                    val key = media.progressKey
                    if (item == null) progressDeleteTimes[key] = at
                    progressRows[key] = item?.let {
                        WatchProgress(media.id, media.type, "", null, null, null,
                            it["videoId"]?.takeUnless(JsonElement::isJsonNull)?.asString ?:
                                if (media.episode == null) media.id else "${media.id}:${media.season}:${media.episode}",
                            media.season, media.episode, null, it["positionMs"].asLong, it["durationMs"].asLong, at)
                    }
                }
                "watched" -> {
                    val key = Triple(media.id, media.season, media.episode)
                    watchedRows[key] = if (value?.asBoolean == true) {
                        WatchedItem(media.id, media.type, "", media.season, media.episode, at)
                    } else null
                    watchedTimes[key] = at
                }
            }
        }
        progress.applyRemoteChanges(progressRows.mapNotNull { (key, value) -> value?.let { key to it } }.toMap(),
            progressRows.filterValues { it == null }.keys, lastSuccessfulPushMs = 0L, profileId = profile,
            deleteThrough = progressDeleteTimes)
        watched.applyRemoteChanges(watchedRows.values.filterNotNull(), watchedRows.filterValues { it == null }.keys.toList(),
            profileId = profile, sourceTimes = watchedTimes)
    }
}
