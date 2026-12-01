package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.simkl.SimklAnimeIdPreference
import com.nuvio.tv.domain.model.LibrarySourceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

enum class WatchProgressSource {
    TRAKT,
    SIMKL,
    MDBLIST,
    NUVIO_SYNC;

    companion object {
        fun fromStorage(value: String?): WatchProgressSource {
            return entries.firstOrNull { it.name == value } ?: TRAKT
        }
    }
}

enum class MoreLikeThisSourcePreference {
    TRAKT,
    TMDB,
    SIMKL
}

@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class TraktSettingsDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        private const val FEATURE = "trakt_settings"
        const val CONTINUE_WATCHING_DAYS_CAP_ALL = 0
        const val DEFAULT_CONTINUE_WATCHING_DAYS_CAP = 60
        const val DEFAULT_SHOW_UNAIRED_NEXT_UP = true
        const val DEFAULT_SHOW_META_COMMENTS = true
        val DEFAULT_WATCH_PROGRESS_SOURCE = WatchProgressSource.TRAKT
        val DEFAULT_LIBRARY_SOURCE_MODE = LibrarySourceMode.TRAKT
        val DEFAULT_MORE_LIKE_THIS_SOURCE = MoreLikeThisSourcePreference.TRAKT
        const val MIN_CONTINUE_WATCHING_DAYS_CAP = 7
        const val MAX_CONTINUE_WATCHING_DAYS_CAP = 365
    }

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val continueWatchingDaysCapKey = intPreferencesKey("continue_watching_days_cap")
    private val dismissedNextUpKeysKey = stringSetPreferencesKey("dismissed_next_up_keys")
    private val showUnairedNextUpKey = booleanPreferencesKey("show_unaired_next_up")
    private val nextUpFromFurthestEpisodeKey = booleanPreferencesKey("next_up_from_furthest_episode")
    private val showMetaCommentsKey = booleanPreferencesKey("show_meta_comments")
    private val watchProgressSourceKey = stringPreferencesKey("watch_progress_source")
    private val librarySourceModeKey = stringPreferencesKey("library_source_mode")
    private val rememberedWatchProgressSourceKey = stringPreferencesKey("remembered_watch_progress_source")
    private val rememberedLibrarySourceModeKey = stringPreferencesKey("remembered_library_source_mode")
    private val moreLikeThisSourceKey = stringPreferencesKey("more_like_this_source")
    private val simklAnimeIdPreferenceKey = stringPreferencesKey("simkl_anime_id_preference")

    val continueWatchingDaysCap: Flow<Int> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            normalizeContinueWatchingDaysCap(
                prefs[continueWatchingDaysCapKey] ?: DEFAULT_CONTINUE_WATCHING_DAYS_CAP
            )
        }
    }

    val dismissedNextUpKeys: Flow<Set<String>> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            val raw = prefs[dismissedNextUpKeysKey] ?: emptySet()
            // Normalize: extract contentId from legacy "contentId|season|episode" keys
            // so the check `contentId in dismissedSet` works for both old and new formats.
            raw.mapTo(mutableSetOf()) { it.substringBefore("|") }
        }
    }

    val showUnairedNextUp: Flow<Boolean> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            prefs[showUnairedNextUpKey] ?: DEFAULT_SHOW_UNAIRED_NEXT_UP
        }
    }

    val nextUpFromFurthestEpisode: Flow<Boolean> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            prefs[nextUpFromFurthestEpisodeKey] ?: true
        }
    }

    val showMetaComments: Flow<Boolean> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            prefs[showMetaCommentsKey] ?: DEFAULT_SHOW_META_COMMENTS
        }
    }

    val watchProgressSource: StateFlow<WatchProgressSource> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            WatchProgressSource.fromStorage(prefs[watchProgressSourceKey])
        }
    }.stateIn(scope, SharingStarted.Eagerly, DEFAULT_WATCH_PROGRESS_SOURCE)

    suspend fun getWatchProgressSource(profileId: Int): WatchProgressSource =
        WatchProgressSource.fromStorage(store(profileId).data.first()[watchProgressSourceKey])

    suspend fun getLibrarySourceMode(profileId: Int): LibrarySourceMode {
        val stored = store(profileId).data.first()[librarySourceModeKey]
        return LibrarySourceMode.entries.firstOrNull { it.name == stored } ?: DEFAULT_LIBRARY_SOURCE_MODE
    }

    suspend fun setContinueWatchingDaysCap(days: Int) {
        store().edit { prefs ->
            prefs[continueWatchingDaysCapKey] = normalizeContinueWatchingDaysCap(days)
        }
    }

    private fun normalizeContinueWatchingDaysCap(days: Int): Int {
        return if (days == CONTINUE_WATCHING_DAYS_CAP_ALL) {
            CONTINUE_WATCHING_DAYS_CAP_ALL
        } else {
            days.coerceIn(MIN_CONTINUE_WATCHING_DAYS_CAP, MAX_CONTINUE_WATCHING_DAYS_CAP)
        }
    }

    suspend fun setNextUpFromFurthestEpisode(enabled: Boolean) {
        store().edit { prefs ->
            prefs[nextUpFromFurthestEpisodeKey] = enabled
        }
    }

    private fun hiddenTimeKey(id: String) = androidx.datastore.preferences.core.longPreferencesKey("household_hidden|$id")

    internal suspend fun profileHidden(profile: Int): Map<String, Pair<Long, Boolean>> {
        val prefs = store(profile).data.first()
        val hidden = prefs[dismissedNextUpKeysKey].orEmpty().mapTo(mutableSetOf()) { it.substringBefore("|") }
        val times = prefs.asMap().mapNotNull { (key, value) ->
            if (key.name.startsWith("household_hidden|") && value is Long) key.name.substringAfter('|') to value else null
        }.toMap()
        return (hidden + times.keys).associateWith { (times[it] ?: 1L) to (it in hidden) }
    }

    internal suspend fun applyProfileHidden(profile: Int, rows: Map<String, Pair<Long, Boolean>>) {
        if (rows.isEmpty()) return
        store(profile).edit { prefs ->
            val current = prefs[dismissedNextUpKeysKey].orEmpty().toMutableSet()
            for ((id, record) in rows) {
                val (at, hidden) = record
                if (at <= (prefs[hiddenTimeKey(id)] ?: 0L)) continue
                current.removeAll { it.substringBefore('|') == id }
                if (hidden) current.add(id)
                prefs[hiddenTimeKey(id)] = at
            }
            prefs[dismissedNextUpKeysKey] = current
        }
    }

    suspend fun addDismissedNextUpKey(key: String) {
        if (key.isBlank()) return
        // Store just the contentId (no season/episode suffix) so dismiss
        // survives anime episode remapping and seed changes.
        val contentIdOnly = key.trim().substringBefore("|")
        store().edit { prefs ->
            val current = prefs[dismissedNextUpKeysKey] ?: emptySet()
            prefs[dismissedNextUpKeysKey] = current + contentIdOnly
            prefs[hiddenTimeKey(contentIdOnly)] = maxOf(System.currentTimeMillis(), (prefs[hiddenTimeKey(contentIdOnly)] ?: 0L) + 1)
        }
    }

    suspend fun removeDismissedNextUpKeysForContent(
        contentId: String,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        if (contentId.isBlank()) return
        val trimmed = contentId.trim()
        val prefix = "$trimmed|"
        store(profileId).edit { prefs ->
            val current = prefs[dismissedNextUpKeysKey] ?: emptySet()
            // Remove both legacy format ("contentId|season|episode") and new format ("contentId")
            val filtered = current.filterNot { it == trimmed || it.startsWith(prefix) }
            if (filtered.size != current.size) {
                prefs[dismissedNextUpKeysKey] = filtered.toSet()
                prefs[hiddenTimeKey(trimmed)] = maxOf(System.currentTimeMillis(), (prefs[hiddenTimeKey(trimmed)] ?: 0L) + 1)
            }
        }
    }

    suspend fun setShowUnairedNextUp(enabled: Boolean) {
        store().edit { prefs ->
            prefs[showUnairedNextUpKey] = enabled
        }
    }

    suspend fun setShowMetaComments(enabled: Boolean) {
        store().edit { prefs ->
            prefs[showMetaCommentsKey] = enabled
        }
    }

    suspend fun setWatchProgressSource(
        source: WatchProgressSource,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { prefs ->
            prefs[watchProgressSourceKey] = source.name
        }
    }

    val librarySourceMode: Flow<LibrarySourceMode> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            val stored = prefs[librarySourceModeKey]
            LibrarySourceMode.entries.firstOrNull { it.name == stored } ?: DEFAULT_LIBRARY_SOURCE_MODE
        }
    }

    suspend fun setLibrarySourceMode(
        mode: LibrarySourceMode,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { prefs ->
            prefs[librarySourceModeKey] = mode.name
        }
    }

    suspend fun getRememberedWatchProgressSource(profileId: Int): WatchProgressSource? {
        val stored = store(profileId).data.first()[rememberedWatchProgressSourceKey]
        return WatchProgressSource.entries.firstOrNull { it.name == stored }
    }

    suspend fun setRememberedWatchProgressSource(source: WatchProgressSource?, profileId: Int) {
        store(profileId).edit { prefs ->
            if (source == null) prefs.remove(rememberedWatchProgressSourceKey)
            else prefs[rememberedWatchProgressSourceKey] = source.name
        }
    }

    suspend fun getRememberedLibrarySourceMode(profileId: Int): LibrarySourceMode? {
        val stored = store(profileId).data.first()[rememberedLibrarySourceModeKey]
        return LibrarySourceMode.entries.firstOrNull { it.name == stored }
    }

    suspend fun setRememberedLibrarySourceMode(mode: LibrarySourceMode?, profileId: Int) {
        store(profileId).edit { prefs ->
            if (mode == null) prefs.remove(rememberedLibrarySourceModeKey)
            else prefs[rememberedLibrarySourceModeKey] = mode.name
        }
    }

    val moreLikeThisSource: Flow<MoreLikeThisSourcePreference> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            val stored = prefs[moreLikeThisSourceKey]
            MoreLikeThisSourcePreference.entries.firstOrNull { it.name == stored }
                ?: DEFAULT_MORE_LIKE_THIS_SOURCE
        }
    }

    suspend fun setMoreLikeThisSource(source: MoreLikeThisSourcePreference) {
        store().edit { prefs ->
            prefs[moreLikeThisSourceKey] = source.name
        }
    }

    val simklAnimeIdPreference: Flow<SimklAnimeIdPreference> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            SimklAnimeIdPreference.fromStorage(prefs[simklAnimeIdPreferenceKey])
        }
    }

    suspend fun setSimklAnimeIdPreference(preference: SimklAnimeIdPreference) {
        store().edit { prefs ->
            prefs[simklAnimeIdPreferenceKey] = preference.name
        }
    }
}
