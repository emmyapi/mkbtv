package com.nuvio.tv.core.sync

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem

@androidx.annotation.Keep
data class HouseholdMedia(val type: String, val id: String, val season: Int? = null, val episode: Int? = null) {
    internal val progressKey get() = if (episode != null) "${id}_s${season}e$episode" else id

    companion object {
        private val stableId = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,511}")

        fun from(type: String?, id: String?, season: Int?, episode: Int?): HouseholdMedia? {
            val kind = when (type?.lowercase()) {
                "series", "tv" -> "series"
                "movie" -> "movie"
                else -> return null
            }
            if (id == null || !stableId.matches(id)) return null
            if ((season == null) != (episode == null) || (season ?: 0) !in 0..1_000_000 || (episode ?: 0) !in 0..1_000_000) return null
            if (kind == "movie" && season != null) return null
            return HouseholdMedia(kind, id, season, episode)
        }
    }
}

@androidx.annotation.Keep
data class HouseholdSource(
    val torrentId: String,
    val fileId: String,
    val offerId: String? = null,
    val label: String,
    val seasonPack: Boolean = false,
    val explicit: Boolean = false,
    val at: Long = System.currentTimeMillis(),
    val migrate: Boolean? = null
)

private val sourceId = Regex("[A-Za-z0-9_:.-]{1,256}")
internal fun String.profileText(limit: Int): String {
    val result = StringBuilder()
    codePoints().limit(limit.toLong()).forEach { cp ->
        val category = Character.getType(cp)
        val invalid = category in Character.CONTROL.toInt()..Character.SURROGATE.toInt() ||
            category == Character.UNASSIGNED.toInt() ||
            category in Character.SPACE_SEPARATOR.toInt()..Character.PARAGRAPH_SEPARATOR.toInt()
        result.appendCodePoint(if (invalid) 32 else cp)
    }
    return result.toString()
}

internal fun HouseholdSource.isValid() = sourceId.matches(torrentId) && sourceId.matches(fileId) &&
    (offerId == null || sourceId.matches(offerId)) && label.isNotBlank() && label == label.profileText(160) &&
    !label.contains("://") && !label.startsWith("magnet:", true) && at >= 0L

@androidx.annotation.Keep
data class HouseholdSources(
    val chosen: HouseholdSource? = null,
    val played: HouseholdSource? = null,
    val seasonPack: HouseholdSource? = null
)

@androidx.annotation.Keep
internal data class MeasuredPlayback(
    val sessionId: String,
    val sequence: Int,
    val startedAt: Long,
    val updatedAt: Long,
    val activeMs: Long,
    val positionMs: Long,
    val durationMs: Long,
    val ranges: List<List<Long>>,
    val ended: Boolean,
    val completed: Boolean,
    @Transient val previousSessionOnSwitch: String? = null
)

@androidx.annotation.Keep
internal data class ProfileChange(
    val media: HouseholdMedia,
    val field: String,
    val at: Long,
    val origin: String,
    val value: JsonElement,
    val cloudEventId: Long? = null
)

internal fun WatchProgress.profileChange(origin: String, eventId: Long? = null): ProfileChange? {
    val media = HouseholdMedia.from(contentType, contentId, season, episode) ?: return null
    if (duration < 0 || position < 0 || lastWatched <= 0) return null
    val progress = JsonObject().apply {
        addProperty("positionMs", position)
        addProperty("durationMs", duration)
        if (videoId.matches(Regex("[a-zA-Z0-9.:_-]{1,200}"))) addProperty("videoId", videoId)
    }
    return ProfileChange(media, "progress", lastWatched, origin, progress, eventId)
}

internal fun WatchedItem.profileChange(origin: String, eventId: Long? = null) =
    HouseholdMedia.from(contentType, contentId, season, episode)?.let { media ->
        ProfileChange(media, "watched", watchedAt, origin, JsonPrimitive(true), eventId)
    }

internal fun HouseholdMedia.removal(field: String, at: Long, origin: String, eventId: Long? = null) =
    ProfileChange(this, field, at, origin, if (field == "progress") JsonNull.INSTANCE else JsonPrimitive(false), eventId)
