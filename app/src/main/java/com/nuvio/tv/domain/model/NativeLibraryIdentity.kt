package com.nuvio.tv.domain.model

import com.nuvio.tv.data.mediaserver.ServerItemRef

/** Exact source IDs own the saved row. Public title IDs can locate it from another surface. */
internal data class NativeLibraryIdentity(
    val id: String,
    val type: String,
    val imdbId: String? = null,
    val tmdbId: Int? = null
) {
    val imdb get() = normalizedImdb(id) ?: normalizedImdb(imdbId)
    val tmdb get() = tmdbPrefix.matchEntire(id.trim())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        ?: tmdbId?.takeIf { it > 0 }

    fun find(items: List<SavedLibraryItem>, forEdit: Boolean = false): SavedLibraryItem? {
        val raw = id.trim()
        val rawType = type.trim()
        items.firstOrNull { it.id.trim() == raw && it.type.trim().equals(rawType, ignoreCase = true) }?.let { return it }

        val kind = mediaKind(type) ?: return null
        val candidates = items.asSequence().filter { mediaKind(it.type) == kind }
        val sameId = candidates.filter { it.id.trim() == raw }.toList()
        if (sameId.isNotEmpty()) return unique(sameId, forEdit)

        val imdb = this.imdb
        val tmdb = this.tmdb
        if (ServerItemRef.isServerId(raw) || (imdb == null && tmdb == null)) return null
        val matches = candidates.filterNot { ServerItemRef.isServerId(it.id) }.filter { item ->
            val other = item.nativeIdentity()
            val otherImdb = other.imdb
            val otherTmdb = other.tmdb
            val imdbConflict = imdb != null && otherImdb != null && imdb != otherImdb
            val tmdbConflict = tmdb != null && otherTmdb != null && tmdb != otherTmdb
            !imdbConflict && !tmdbConflict &&
                ((imdb != null && imdb == otherImdb) || (tmdb != null && tmdb == otherTmdb))
        }.take(2).toList()
        return unique(matches, forEdit)
    }

    private fun unique(matches: List<SavedLibraryItem>, forEdit: Boolean): SavedLibraryItem? {
        require(!forEdit || matches.size <= 1) { "Open the saved title from its playlist to edit these memberships" }
        return matches.singleOrNull()
    }

    private companion object {
        val imdbPattern = Regex("(?:imdb:)?(tt[0-9]+)", RegexOption.IGNORE_CASE)
        val tmdbPrefix = Regex("tmdb:([0-9]+)", RegexOption.IGNORE_CASE)

        fun normalizedImdb(id: String?) = id?.trim()?.let { imdbPattern.matchEntire(it) }?.groupValues?.get(1)?.lowercase()

        fun mediaKind(type: String): String? = when (type.trim().lowercase()) {
            "movie", "film" -> "movie"
            "series", "tv", "show", "anime" -> "series"
            else -> null
        }
    }
}

internal fun SavedLibraryItem.nativeIdentity() = NativeLibraryIdentity(id, type, imdbId, tmdbId)
