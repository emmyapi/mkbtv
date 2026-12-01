package com.nuvio.tv.core.player

import com.nuvio.tv.core.sync.HouseholdMedia
import com.nuvio.tv.core.sync.HouseholdSource
import com.nuvio.tv.core.sync.HouseholdSources
import com.nuvio.tv.core.sync.profileText
import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import com.nuvio.tv.domain.model.HouseholdSourceMark
import com.nuvio.tv.domain.model.Stream

private val opaqueId = Regex("[0-9a-f]{64}")
private val episodeId = Regex("(.+):([0-9]+):([0-9]+)")

internal fun householdMedia(type: String?, videoId: String?): HouseholdMedia? {
    if (videoId == null) return null
    if (type == "movie") return HouseholdMedia.from(type, videoId, null, null)
    val match = episodeId.matchEntire(videoId) ?: return null
    return HouseholdMedia.from(type, match.groupValues[1], match.groupValues[2].toIntOrNull(), match.groupValues[3].toIntOrNull())
}

internal fun Stream.householdSource(explicit: Boolean = false): HouseholdSource? {
    if (addonName != HOUSEHOLD_ADDON || isExternal()) return null
    val hints = behaviorHints ?: return null
    val torrent = hints.nuvioTorrentId?.takeIf(opaqueId::matches) ?: return null
    val file = hints.nuvioFileId?.takeIf(opaqueId::matches) ?: return null
    val offer = hints.nuvioSourceId?.takeIf(opaqueId::matches) ?: return null
    return HouseholdSource(torrent, file, offer, safeReleaseLabel(hints.filename), hints.nuvioSeasonPack == true, explicit, migrate = true.takeIf { householdMark.migrateLegacy })
}

private fun safeReleaseLabel(filename: String?): String =
    filename.orEmpty().substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('\\')
        .profileText(160).trim().takeUnless { it.isEmpty() || it.startsWith("magnet:", true) } ?: HOUSEHOLD_ADDON

internal fun HouseholdSource.routeKey(): String =
    listOf(torrentId, fileId, offerId, if (seasonPack) "1" else "0", if (migrate == true) "2" else if (explicit) "1" else "0").joinToString(".")

internal fun sourceFromRoute(key: String?, filename: String?): HouseholdSource? {
    val fields = key?.split('.') ?: return null
    if (fields.size != 5 || !fields.take(3).all(opaqueId::matches) || fields[3] !in listOf("0","1") || fields[4] !in listOf("0","1","2")) return null
    return HouseholdSource(fields[0], fields[1], fields[2], safeReleaseLabel(filename), fields[3] == "1", fields[4] != "0", migrate = true.takeIf { fields[4] == "2" })
}

/** Keep the displayed bitrate order. Pick just one of the offers for each remembered file. */
internal fun List<Stream>.withHouseholdHistory(history: HouseholdSources): List<Stream> {
    fun match(source: HouseholdSource?): Int? {
        if (source == null) return null
        val files = indices.filter { i ->
            this[i].behaviorHints?.let { it.nuvioTorrentId == source.torrentId && it.nuvioFileId == source.fileId } == true
        }
        return files.firstOrNull { this[it].behaviorHints?.nuvioSourceId == source.offerId } ?: files.firstOrNull()
    }
    val chosen = match(history.chosen)
    val played = match(history.played)
    return mapIndexed { index, stream ->
        val hints = stream.behaviorHints
        val pack = history.seasonPack != null && history.seasonPack.torrentId == hints?.nuvioTorrentId
        stream.copy(householdMark = HouseholdSourceMark(
            chosen = index == chosen, played = index == played, pack = pack,
            hasChosen = history.chosen != null,
            packOffer = pack && hints?.nuvioSourceId == history.seasonPack?.offerId,
            unavailable = history.played?.label?.takeIf { played == null && index == 0 }
        ))
    }
}

internal fun List<Stream>.preferredHouseholdOffers(): List<Stream> =
    filter { it.householdMark.priority < 4 }.sortedBy { it.householdMark.priority }
