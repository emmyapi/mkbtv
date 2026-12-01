package com.nuvio.tv.core.sync

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.squareup.moshi.JsonClass
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.domain.model.WatchProgress
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val profileGson = Gson()
internal fun profileBody(profile: Int, vararg fields: Pair<String, Any>) = JsonObject().apply {
    addProperty("profile", profile)
    for ((name, value) in fields) {
        val json = when (value) {
            is JsonElement -> value
            is List<*> -> JsonArray().apply { value.forEach { add(it as? JsonElement ?: profileGson.toJsonTree(it)) } }
            else -> profileGson.toJsonTree(value)
        }
        add(name, json)
    }
}

private fun HouseholdMedia.storageId() = "${type}|${id}|${season}|${episode}"

internal data class PendingProfileValue(val key: Preferences.Key<String>, val raw: String) {
    val body: JsonObject get() = JsonParser.parseString(raw).asJsonObject
}

@androidx.annotation.Keep
private data class LocalViewing(val viewingId: String, val sessionId: String, val completed: Boolean)

@JsonClass(generateAdapter = true)
internal data class HomeVisitNumber(val device: String, val sequence: Long)

/** Last confirmed player completion. The durable per-device sequence coalesces offline events. */
@JsonClass(generateAdapter = true)
@androidx.annotation.Keep
internal data class HomePlayback(
    val device: String, val sequence: Long, val type: String, val id: String?, val at: Long
)

@Singleton
class HouseholdProfileOutbox internal constructor(
    private val factory: ProfileDataStoreFactory,
    private val identity: SyncClientIdentity,
    internal val enabled: Boolean
) {
    @Inject constructor(factory: ProfileDataStoreFactory, identity: SyncClientIdentity) :
        this(factory, identity, BuildConfig.MKBTV_DISCOVERY_ORIGIN.isNotBlank())
    private fun store(profile: Int) = factory.get(profile, "household_profile")
    private val cursor = longPreferencesKey("state_cursor")
    private val deviceId by lazy { UUID.nameUUIDFromBytes(identity.currentClientId().toByteArray()).toString() }

    // Resetting this profile's local store also resets its counters. Start a new lineage then.
    private val homeDeviceKey = stringPreferencesKey("home_event_device")
    private fun homeDevice(prefs: MutablePreferences): String =
        prefs[homeDeviceKey] ?: UUID.randomUUID().toString().also { prefs[homeDeviceKey] = it }

    private val visitId = stringPreferencesKey("home_visit_id")
    private val visitSequence = longPreferencesKey("home_visit_sequence")

    internal suspend fun visitNumber(profile: Int, id: String): HomeVisitNumber {
        val prefs = store(profile).edit {
            homeDevice(it)
            if (it[visitId] != id) {
                it[visitId] = id
                it[visitSequence] = (it[visitSequence] ?: 0L) + 1
            }
        }
        return HomeVisitNumber(requireNotNull(prefs[homeDeviceKey]), requireNotNull(prefs[visitSequence]))
    }

    private val lastCompletion = stringPreferencesKey("home_playback")
    private val discoveryId = Regex("tt[0-9]{1,12}|tmdb:[0-9]{1,12}")

    internal fun homePlayback(profile: Int) = store(profile).data.map { prefs ->
        prefs[lastCompletion]?.let { profileGson.fromJson(it, HomePlayback::class.java) }
    }

    private fun recordHomePlayback(prefs: MutablePreferences, media: HouseholdMedia, at: Long) {
        val previous = prefs[lastCompletion]?.let { profileGson.fromJson(it, HomePlayback::class.java) }
        prefs[lastCompletion] = profileGson.toJson(HomePlayback(
            homeDevice(prefs), (previous?.sequence ?: 0L) + 1, media.type, media.id.takeIf(discoveryId::matches), at
        ))
    }

    internal suspend fun externalCompletion(profile: Int, media: HouseholdMedia, at: Long) {
        if (enabled) store(profile).edit { recordHomePlayback(it, media, at) }
    }

    internal suspend fun serverViewing(profile: Int, media: HouseholdMedia, id: String) {
        if (runCatching { UUID.fromString(id) }.isFailure) return
        val key = stringPreferencesKey("view|${media.storageId()}")
        store(profile).edit { prefs ->
            if (prefs[key] == null) prefs[key] = profileGson.toJson(LocalViewing(id, "", false))
        }
    }

    internal suspend fun checkpoint(profile: Int, media: HouseholdMedia, sample: MeasuredPlayback) {
        if (!enabled) return
        val link = stringPreferencesKey("view|${media.storageId()}")
        val key = stringPreferencesKey("out|session|${sample.sessionId}")
        store(profile).edit { prefs ->
            val pendingSequence = prefs[key]?.let {
                JsonParser.parseString(it).asJsonObject["playback"].asJsonObject["sequence"].asInt
            }
            if (pendingSequence != null && pendingSequence >= sample.sequence) return@edit
            val previous = prefs[link]?.let { profileGson.fromJson(it, LocalViewing::class.java) }
            val restart = previous?.completed == true && previous.sessionId != sample.sessionId &&
                previous.sessionId != sample.previousSessionOnSwitch &&
                sample.positionMs <= 30_000 && sample.sequence == 1
            val viewingId = if (restart || previous == null) sample.sessionId else previous.viewingId
            val completed = sample.completed || (!restart && previous?.completed == true)
            val finishedViewing = sample.completed && sample.activeMs > 0 &&
                !WatchProgress.isShortPlaceholderDuration(sample.durationMs)
            if (finishedViewing && (restart || previous?.completed != true)) {
                recordHomePlayback(prefs, media, sample.updatedAt)
            }
            prefs[link] = profileGson.toJson(LocalViewing(viewingId, sample.sessionId, completed))
            val playback = profileGson.toJsonTree(sample).asJsonObject.apply {
                addProperty("viewingId", viewingId)
                addProperty("deviceId", deviceId)
            }
            prefs[key] = profileBody(profile, "media" to media, "playback" to playback).toString()
        }
    }

    private fun sourceKey(media: HouseholdMedia) = stringPreferencesKey("sources|${media.storageId()}")
    private fun packKey(media: HouseholdMedia) = stringPreferencesKey("pack|${media.id}|${media.season}")
    private fun readSources(prefs: Preferences, media: HouseholdMedia): HouseholdSources {
        val sources = prefs[sourceKey(media)]?.let { profileGson.fromJson(it, HouseholdSources::class.java) } ?: HouseholdSources()
        return sources.copy(seasonPack = prefs[packKey(media)]?.let { profileGson.fromJson(it, HouseholdSource::class.java) })
    }

    internal suspend fun sources(profile: Int, media: HouseholdMedia) = readSources(store(profile).data.first(), media)

    internal suspend fun cacheSources(profile: Int, media: HouseholdMedia, remote: HouseholdSources): HouseholdSources {
        val result = store(profile).edit { prefs ->
            val cached = readSources(prefs, media)
            fun latest(a: HouseholdSource?, b: HouseholdSource?) = listOfNotNull(a,b).maxByOrNull { it.at }
            val chosen = if (remote.chosen != null && cached.chosen?.migrate == true) remote.chosen else latest(remote.chosen, cached.chosen)
            val pack = when {
                remote.seasonPack == null -> cached.seasonPack
                cached.seasonPack?.migrate == true || cached.seasonPack?.explicit != true -> remote.seasonPack
                !remote.seasonPack.explicit -> cached.seasonPack
                else -> latest(remote.seasonPack, cached.seasonPack)
            }
            val sources = HouseholdSources(chosen, latest(remote.played, cached.played), pack)
            prefs[sourceKey(media)] = profileGson.toJson(sources.copy(seasonPack = null))
            sources.seasonPack?.let { prefs[packKey(media)] = profileGson.toJson(it) }
        }
        return readSources(result, media)
    }

    internal suspend fun source(profile: Int, media: HouseholdMedia, source: HouseholdSource, sessionId: String? = null) {
        if (!enabled || !source.isValid()) return
        val key = stringPreferencesKey("out|source|${media.storageId()}|${sessionId ?: source.at}")
        store(profile).edit { prefs ->
            val oldAt = prefs[key]?.let { JsonParser.parseString(it).asJsonObject["source"].asJsonObject["at"].asLong }
            if (oldAt == null || source.at >= oldAt) {
                val wire = profileGson.toJsonTree(source).asJsonObject
                if (sessionId != null) wire.addProperty("sessionId", sessionId)
                prefs[key] = profileBody(profile, "media" to media, "source" to wire).toString()
                val known = readSources(prefs, media)
                val canChoose = source.explicit && (source.migrate != true || known.chosen == null)
                val chosen = if (canChoose && source.at >= (known.chosen?.at ?: 0L)) source else known.chosen
                val played = if (source.at >= (known.played?.at ?: 0L)) source else known.played
                prefs[sourceKey(media)] = profileGson.toJson(HouseholdSources(chosen, played))
                val canSetPack = known.seasonPack == null && (source.migrate != true || known.chosen == null) ||
                    canChoose && source.migrate != true && (known.seasonPack?.explicit != true || source.at >= known.seasonPack.at)
                if (source.seasonPack && media.season != null && canSetPack)
                    prefs[packKey(media)] = profileGson.toJson(source)
            }
        }
    }

    internal suspend fun changes(profile: Int, changes: Collection<ProfileChange>) {
        if (!enabled || changes.isEmpty()) return
        store(profile).edit { prefs ->
            for (change in changes) {
                if (change.at <= 0) continue
                val cloud = change.cloudEventId != null
                val key = stringPreferencesKey("out|change|${change.media.storageId()}|${change.field}|$cloud")
                val old = prefs[key]?.let { JsonParser.parseString(it).asJsonObject }
                val time = if (cloud) "cloudEventId" else "at"
                val stamp = change.cloudEventId ?: change.at
                if (old != null && old[time].asLong > stamp) continue
                prefs[key] = profileGson.toJsonTree(change).asJsonObject.apply {
                    // A null progress value is the tombstone.
                    add("value", change.value)
                }.toString()
            }
        }
    }

    internal suspend fun recent(profile: Int, at: Long, queries: List<String>) {
        if (!enabled) return
        val key = stringPreferencesKey("out|recent")
        store(profile).edit { prefs ->
            val previous = prefs[key]?.let { JsonParser.parseString(it).asJsonObject["recentSearches"].asJsonObject["at"].asLong }
            if (previous == null || previous <= at) prefs[key] = profileBody(profile,
                "recentSearches" to mapOf("queries" to queries.map { it.profileText(256) }.filter { it.isNotBlank() }.take(50), "at" to at)).toString()
        }
    }

    internal fun pending(profile: Int) = store(profile).data.map { prefs ->
        prefs.asMap().mapNotNull { (key, value) ->
            if (key.name.startsWith("out|") && value is String) PendingProfileValue(stringPreferencesKey(key.name), value)
            else null
        }
    }

    internal suspend fun acknowledge(profile: Int, sent: List<PendingProfileValue>) {
        store(profile).edit { prefs ->
            for ((key, raw) in sent) if (prefs[key] == raw) prefs.remove(key)
        }
    }

    internal suspend fun cursor(profile: Int) = store(profile).data.first()[cursor] ?: 0L
    internal suspend fun advance(profile: Int, revision: Long) {
        store(profile).edit { prefs -> prefs[cursor] = maxOf(revision, prefs[cursor] ?: 0L) }
    }
}
