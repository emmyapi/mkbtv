package com.nuvio.tv.domain.model

import java.util.UUID

/** A membership edit carries only the keys changed by the user. Item metadata keeps its source ID. */
internal data class NativeLibraryOperation(
    val kind: String,
    val id: String = UUID.randomUUID().toString(),
    val key: String? = null,
    val name: String? = null,
    val order: List<String>? = null,
    val item: SavedLibraryItem? = null,
    val add: Map<String, Long>? = null,
    val remove: List<String>? = null,
    val contentId: String? = null,
    val contentType: String? = null,
    val before: NativeLibraryIdentity? = null,
    val after: NativeLibraryIdentity? = null
)

// Old playlists and new additions follow membership time until their owner arranges them.
internal fun <T> manualPlaylistOrder(
    rank: (T) -> Int?, added: (T) -> Long, type: (T) -> String, id: (T) -> String
): Comparator<T> = compareBy<T> { rank(it) ?: Int.MAX_VALUE }.thenBy(added).thenBy(type).thenBy(id)

internal data class NativeLibraryRequest(
    val profile: Int,
    val revision: String?,
    val operations: List<NativeLibraryOperation>,
    val includeSnapshot: Boolean,
    @Transient val localSession: String
)

internal data class NativeLibrarySnapshot(val playlists: List<LocalPlaylist>, val items: List<SavedLibraryItem>)
internal data class NativeLibraryReply(
    val profile: Int,
    val revision: String,
    val acknowledged: List<String>,
    val snapshot: NativeLibrarySnapshot?
)
