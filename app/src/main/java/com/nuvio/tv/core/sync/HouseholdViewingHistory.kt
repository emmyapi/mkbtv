package com.nuvio.tv.core.sync

import com.google.gson.JsonObject
import java.io.IOException
import java.util.Locale

internal data class HouseholdHistoryRow(
    val origin: String, val startedAt: Long, val updatedAt: Long,
    val activeMs: Long?, val uniqueMs: Long?, val completed: Boolean
)

internal data class HouseholdHistoryPage(val history: List<HouseholdHistoryRow>, val nextCursor: String?) {
    companion object {
        fun read(reply: JsonObject): HouseholdHistoryPage {
            val rows = reply.getAsJsonArray("history") ?: throw IOException("Missing profile history")
            return HouseholdHistoryPage(rows.map { element ->
                val row = element.asJsonObject
                fun millis(field: String) = row[field]?.takeUnless { it.isJsonNull }?.asLong?.takeIf { it >= 0L }
                val origin = row["origin"].asString
                val start = millis("startedAt") ?: throw IOException("Missing profile date")
                val end = millis("updatedAt") ?: throw IOException("Missing profile date")
                val active = millis("activeMs").takeIf { origin == "measured" }
                val unique = millis("uniqueMs").takeIf { origin == "measured" }
                if (origin == "measured" && (active == null || unique == null)) throw IOException("Invalid viewing duration")
                HouseholdHistoryRow(origin, start, end, active, unique, row["completed"].asBoolean)
            }, reply["nextHistoryCursor"]?.takeUnless { it.isJsonNull }?.asString)
        }
    }
}

internal fun formatViewingDuration(ms: Long): String {
    val total = ms / 1_000L
    return String.format(Locale.ROOT, "%d:%02d:%02d", total / 3_600, (total / 60) % 60, total % 60)
}
