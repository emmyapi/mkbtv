package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.BuildConfig
import com.google.gson.Gson
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tracking.LOCAL_LIBRARY_LIST_KEY
import com.nuvio.tv.core.sync.library.LibrarySyncLocalStore
import com.nuvio.tv.domain.model.LibraryDeltaApplyResult
import com.nuvio.tv.domain.model.LibraryDeltaEvent
import com.nuvio.tv.domain.model.LibrarySnapshotApplyResult
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.LibrarySyncReducer
import com.nuvio.tv.domain.model.LibrarySyncState
import com.nuvio.tv.domain.model.LocalPlaylist
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.NativeLibraryOperation
import com.nuvio.tv.domain.model.manualPlaylistOrder
import com.nuvio.tv.domain.model.NativeLibraryRequest
import com.nuvio.tv.domain.model.NativeLibraryReply
import com.nuvio.tv.domain.model.NativeLibraryIdentity
import com.nuvio.tv.domain.model.nativeIdentity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryPreferences internal constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager,
    private val household: Boolean
) : LibrarySyncLocalStore {
    @Inject constructor(factory: ProfileDataStoreFactory, profileManager: ProfileManager) :
        this(factory, profileManager, BuildConfig.MKBTV_DISCOVERY_ORIGIN.isNotBlank())

    private val nativeSessionKey = stringPreferencesKey("native_library_journal_session")
    private val nativeJournalKey = stringPreferencesKey("native_library_pending_operations")
    private val nativeRevisionKey = stringPreferencesKey("native_library_server_revision")
    private val nativeEditKey = longPreferencesKey("native_library_local_edit")

    private val gson = Gson()
    private val libraryItemsKey = stringSetPreferencesKey("library_items")
    private val playlistsKey = stringPreferencesKey("native_playlists")
    private val sortOptionKey = stringPreferencesKey("library_sort_option")
    private val lastSelectedListKey = stringPreferencesKey("library_last_selected_list")
    private val lastSelectedTypeKey = stringPreferencesKey("library_last_selected_type")
    private val deltaCursorKey = longPreferencesKey("library_delta_cursor")
    private val deltaInitializedKey = booleanPreferencesKey("library_delta_initialized")
    private val pendingUpsertKeysKey = stringSetPreferencesKey("library_pending_upserts")
    private val pendingDeleteKeysKey = stringSetPreferencesKey("library_pending_deletes")
    private val mutationRevisionKey = longPreferencesKey("library_mutation_revision")

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    val sortOption: Flow<String?> = profileManager.activeProfileId.flatMapLatest { profileId ->
        factory.get(profileId, FEATURE).data.map { preferences ->
            preferences[sortOptionKey]
        }
    }

    val libraryItems: Flow<List<SavedLibraryItem>> =
        profileManager.activeProfileId.flatMapLatest { profileId ->
            factory.get(profileId, FEATURE).data.map { preferences ->
                preferences.toLibrarySyncState().items
            }
        }

    val playlists: Flow<List<LocalPlaylist>> = profileManager.activeProfileId.flatMapLatest { profileId ->
        store(profileId).data.map { it.readPlaylists() }
    }

    private fun Preferences.readPlaylists(): List<LocalPlaylist> =
        this[playlistsKey]?.let { gson.fromJson(it, Array<LocalPlaylist>::class.java).toList() }.orEmpty()

    private fun Preferences.nativeJournal(): List<NativeLibraryOperation> =
        this[nativeJournalKey]?.let { gson.fromJson(it, Array<NativeLibraryOperation>::class.java).toList() }.orEmpty()

    private fun MutablePreferences.initializeNativeJournal() {
        if (!household || this[nativeSessionKey] != null) return
        val state = toLibrarySyncState()
        val imports = buildList {
            for (list in readPlaylists()) add(NativeLibraryOperation("seedList", key = list.key, name = list.name))
            for (item in state.items) add(NativeLibraryOperation("seedItem", item = item, add = item.memberships))
            for (delete in state.pendingDeleteKeys) {
                add(NativeLibraryOperation("editItem", contentId = delete.contentId, contentType = delete.contentType,
                    remove = listOf(LOCAL_LIBRARY_LIST_KEY)))
            }
        }
        this[nativeJournalKey] = gson.toJson(imports)
        this[nativeSessionKey] = UUID.randomUUID().toString()
        remove(pendingUpsertKeysKey)
        remove(pendingDeleteKeysKey)
    }

    private fun MutablePreferences.enqueue(operation: NativeLibraryOperation) {
        if (!household) return
        this[nativeJournalKey] = gson.toJson(nativeJournal() + operation)
        this[nativeEditKey] = (this[nativeEditKey] ?: 0L) + 1L
    }

    internal fun nativeEdits(profileId: Int): Flow<Long> =
        store(profileId).data.map { it[nativeEditKey] ?: 0L }.distinctUntilChanged()

    internal suspend fun nativeRequest(profileId: Int): NativeLibraryRequest {
        val prefs = store(profileId).edit { it.initializeNativeJournal() }
        val pending = prefs.nativeJournal()
        // Keep large first-upgrade imports below the request limit without splitting an individual edit.
        var bytes = 0
        val batch = pending.take(50).takeWhile { operation ->
            val size = gson.toJson(operation).toByteArray(Charsets.UTF_8).size
            val fits = bytes == 0 || bytes + size < 4 * 1024 * 1024
            bytes += size
            fits
        }
        return NativeLibraryRequest(profileId, prefs[nativeRevisionKey], batch, batch.size == pending.size,
            checkNotNull(prefs[nativeSessionKey]))
    }

    /** A concurrent edit remains visible until the server has acknowledged it too. */
    internal suspend fun acceptNativeReply(request: NativeLibraryRequest, reply: NativeLibraryReply): Boolean {
        val sent = request.operations.map { it.id }
        require(reply.profile == request.profile && reply.acknowledged == sent && reply.revision.isNotBlank())
        require(!request.includeSnapshot || reply.snapshot != null || request.revision == reply.revision)
        val prefs = store(request.profile).edit { prefs ->
            // Sign-out or profile deletion can clear/recreate this numbered store while HTTP is in flight.
            check(prefs[nativeSessionKey] == request.localSession) { "Library profile changed" }
            val pending = prefs.nativeJournal()
            check(pending.take(sent.size).map { it.id } == sent)
            val remaining = pending.drop(sent.size)
            if (sent.isNotEmpty()) prefs[nativeJournalKey] = gson.toJson(remaining)
            if (remaining.isEmpty() && request.includeSnapshot) {
                reply.snapshot?.let { snapshot ->
                    val keys = snapshot.playlists.map { it.key }.toSet() + LOCAL_LIBRARY_LIST_KEY
                    require(snapshot.items.all { item ->
                        item.id.isNotBlank() && item.type.isNotBlank() && item.memberships.isNotEmpty() &&
                            keys.containsAll(item.memberships.keys)
                    })
                    prefs[playlistsKey] = gson.toJson(snapshot.playlists)
                    prefs.writeLibrarySyncState(LibrarySyncState(items = snapshot.items))
                }
                prefs[nativeRevisionKey] = reply.revision
            }
        }
        return prefs.nativeJournal().isEmpty()
    }

    suspend fun createPlaylist(name: String, profileId: Int, firstItem: SavedLibraryItem? = null): LocalPlaylist {
        val title = name.trim().also { require(it.isNotEmpty()) { "Enter a playlist name" } }
        val playlist = LocalPlaylist(LocalPlaylist.KEY_PREFIX + UUID.randomUUID().toString(), title)
        store(profileId).edit { preferences ->
            preferences.initializeNativeJournal()
            preferences[playlistsKey] = gson.toJson(preferences.readPlaylists() + playlist)
            if (firstItem == null) {
                preferences.enqueue(NativeLibraryOperation("create", key = playlist.key, name = title))
            } else {
                val state = preferences.toLibrarySyncState()
                val source = firstItem.nativeIdentity().find(state.items, forEdit = true) ?: firstItem
                val updated = LibrarySyncReducer.changeMemberships(state, firstItem, mapOf(playlist.key to true), System.currentTimeMillis())
                val saved = updated.items.single { it.id == source.id && it.type == source.type }
                val at = saved.memberships.getValue(playlist.key)
                preferences.writeLibrarySyncState(updated)
                preferences.enqueue(NativeLibraryOperation("createWithItem", key = playlist.key, name = title, item = saved,
                    add = mapOf(playlist.key to at)))
            }
        }
        return playlist
    }

    suspend fun renamePlaylist(key: String, name: String, profileId: Int) {
        val title = name.trim().also { require(it.isNotEmpty()) { "Enter a playlist name" } }
        store(profileId).edit { preferences ->
            preferences.initializeNativeJournal()
            val lists = preferences.readPlaylists()
            require(lists.any { it.key == key }) { "Playlist no longer exists" }
            preferences[playlistsKey] = gson.toJson(lists.map { if (it.key == key) it.copy(name = title) else it })
            preferences.enqueue(NativeLibraryOperation("rename", key = key, name = title))
        }
    }

    suspend fun reorderPlaylists(orderedKeys: List<String>, profileId: Int) {
        store(profileId).edit { preferences ->
            preferences.initializeNativeJournal()
            val lists = preferences.readPlaylists().associateBy { it.key }
            require(orderedKeys.size == lists.size && orderedKeys.toSet() == lists.keys) {
                "The playlists changed. Reopen the playlist manager and try again."
            }
            preferences[playlistsKey] = gson.toJson(orderedKeys.map(lists::getValue))
            preferences.enqueue(NativeLibraryOperation("reorder", order = orderedKeys))
        }
    }

    suspend fun deletePlaylist(key: String, profileId: Int) {
        store(profileId).edit { preferences ->
            preferences.initializeNativeJournal()
            val lists = preferences.readPlaylists()
            require(lists.any { it.key == key }) { "Playlist no longer exists" }
            preferences[playlistsKey] = gson.toJson(lists.filterNot { it.key == key })
            preferences.enqueue(NativeLibraryOperation("delete", key = key))
            val state = preferences.toLibrarySyncState()
            preferences.writeLibrarySyncState(state.copy(items = state.items.mapNotNull { it.withoutPlaylist(key) }))
        }
    }

    /** Exchange the two visible slots. Filtered-out titles keep their positions. */
    internal suspend fun orderPlaylistPair(profileId: Int, key: String, before: NativeLibraryIdentity, after: NativeLibraryIdentity) {
        store(profileId).edit { preferences ->
            preferences.initializeNativeJournal()
            val state = preferences.toLibrarySyncState()
            val ordered = state.items.filter { key in it.memberships }.sortedWith(
                manualPlaylistOrder({ it.playlistRanks?.get(key) }, { it.memberships.getValue(key) },
                    SavedLibraryItem::type, SavedLibraryItem::id)
            ).toMutableList()
            val firstItem = requireNotNull(before.find(state.items, forEdit = true)) { "Title no longer exists" }
            val secondItem = requireNotNull(after.find(state.items, forEdit = true)) { "Title no longer exists" }
            val first = ordered.indexOf(firstItem)
            val second = ordered.indexOf(secondItem)
            require(first >= 0 && second >= 0 && first != second) { "Playlist membership changed" }
            if (first < second) return@edit
            java.util.Collections.swap(ordered, first, second)
            val ranks = ordered.withIndex().associate { (index, item) -> (item.type to item.id) to index }
            preferences.writeLibrarySyncState(state.copy(items = state.items.map { item ->
                val rank = ranks[item.type to item.id]
                if (rank == null || rank == item.playlistRanks?.get(key)) item
                else item.copy(playlistRanks = item.playlistRanks.orEmpty() + (key to rank))
            }))
            preferences.enqueue(NativeLibraryOperation("orderPair", key = key,
                before = firstItem.nativeIdentity(), after = secondItem.nativeIdentity()))
        }
    }

    suspend fun setSortOption(key: String) {
        store().edit { preferences ->
            preferences[sortOptionKey] = key
        }
    }

    val lastSelectedList: Flow<String?> = profileManager.activeProfileId.flatMapLatest { profileId ->
        factory.get(profileId, FEATURE).data.map { preferences ->
            preferences[lastSelectedListKey]
        }
    }

    suspend fun setLastSelectedList(key: String) {
        store().edit { preferences ->
            preferences[lastSelectedListKey] = key
        }
    }

    val lastSelectedType: Flow<String?> = profileManager.activeProfileId.flatMapLatest { profileId ->
        factory.get(profileId, FEATURE).data.map { preferences ->
            preferences[lastSelectedTypeKey]
        }
    }

    suspend fun setLastSelectedType(key: String) {
        store().edit { preferences ->
            preferences[lastSelectedTypeKey] = key
        }
    }

    fun observeMembership(itemId: String, itemType: String, imdbId: String? = null, tmdbId: Int? = null): Flow<Set<String>> {
        val identity = NativeLibraryIdentity(itemId, itemType, imdbId, tmdbId)
        return libraryItems.map { items -> identity.find(items)?.memberships.orEmpty().keys }
    }

    suspend fun membershipSnapshot(
        itemId: String, itemType: String, profileId: Int, imdbId: String? = null, tmdbId: Int? = null
    ): Map<String, Boolean> {
        val preferences = store(profileId).data.first()
        val identity = NativeLibraryIdentity(itemId, itemType, imdbId, tmdbId)
        val selected = identity.find(preferences.toLibrarySyncState().items)?.memberships.orEmpty()
        return buildMap {
            put(LOCAL_LIBRARY_LIST_KEY, LOCAL_LIBRARY_LIST_KEY in selected)
            preferences.readPlaylists().forEach { put(it.key, it.key in selected) }
        }
    }

    suspend fun editMemberships(
        item: SavedLibraryItem,
        profileId: Int,
        changes: (Set<String>) -> Map<String, Boolean>
    ): Boolean {
        var syncNeeded = false
        store(profileId).edit { preferences ->
            preferences.initializeNativeJournal()
            val state = preferences.toLibrarySyncState()
            val before = item.nativeIdentity().find(state.items, forEdit = true)
            val selected = before?.memberships.orEmpty().keys
            val desired = changes(selected)
            val listKeys = preferences.readPlaylists().map { it.key }.toSet() + LOCAL_LIBRARY_LIST_KEY
            require(desired.none { (key, enabled) -> enabled && key !in listKeys }) { "Playlist no longer exists" }
            val updated = LibrarySyncReducer.changeMemberships(state, item, desired, System.currentTimeMillis())
            if (updated != state) {
                val source = before ?: item
                val after = updated.items.firstOrNull { it.id == source.id && it.type == source.type }
                val memberships = after?.memberships.orEmpty()
                preferences.enqueue(NativeLibraryOperation("editItem", item = after ?: source,
                    add = memberships.filterKeys { it !in selected }, remove = (selected - memberships.keys).toList()))
                preferences.writeLibrarySyncState(updated)
            }
            syncNeeded = !household && updated.mutationRevision != state.mutationRevision
        }
        return syncNeeded
    }

    suspend fun addItem(item: SavedLibraryItem, profileId: Int = profileManager.activeProfileId.value) {
        editMemberships(item, profileId) { mapOf(LOCAL_LIBRARY_LIST_KEY to true) }
    }

    suspend fun getAllItems(
        profileId: Int = profileManager.activeProfileId.value
    ): List<SavedLibraryItem> {
        return getSyncState(profileId).items
    }

    suspend fun updateLogo(
        id: String,
        type: String,
        logo: String,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { preferences ->
            preferences.initializeNativeJournal()
            val state = preferences.toLibrarySyncState()
            val updatedItems = state.items.map { item ->
                if (item.id == id && item.type.equals(type, ignoreCase = true) && item.logo != logo) {
                    item.copy(logo = logo).also {
                        preferences.enqueue(NativeLibraryOperation("editItem", item = it))
                    }
                } else {
                    item
                }
            }
            preferences.writeLibrarySyncState(state.copy(items = updatedItems))
        }
    }

    override suspend fun getSyncState(profileId: Int): LibrarySyncState {
        return store(profileId).data.first().toLibrarySyncState()
    }

    override suspend fun applyRemoteSnapshot(
        profileId: Int,
        remoteItems: Collection<SavedLibraryItem>,
        cursorEventId: Long
    ): LibrarySnapshotApplyResult {
        lateinit var result: LibrarySnapshotApplyResult
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.applySnapshot(
                state = preferences.toLibrarySyncState(),
                remoteItems = remoteItems,
                cursorEventId = cursorEventId
            )
            preferences.writeLibrarySyncState(result.state)
        }
        return result
    }

    override suspend fun applyRemoteDelta(
        profileId: Int,
        events: Collection<LibraryDeltaEvent>
    ): LibraryDeltaApplyResult {
        lateinit var result: LibraryDeltaApplyResult
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.applyDelta(
                state = preferences.toLibrarySyncState(),
                events = events
            )
            preferences.writeLibrarySyncState(result.state)
        }
        return result
    }

    override suspend fun queueAllItemsForPush(profileId: Int): LibrarySyncState {
        lateinit var result: LibrarySyncState
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.queueAllItemsForPush(
                preferences.toLibrarySyncState()
            )
            preferences.writeLibrarySyncState(result)
        }
        return result
    }

    override suspend fun acknowledgePush(
        profileId: Int,
        expectedMutationRevision: Long
    ): Boolean {
        var acknowledged = false
        store(profileId).edit { preferences ->
            val updated = LibrarySyncReducer.acknowledgePush(
                state = preferences.toLibrarySyncState(),
                expectedMutationRevision = expectedMutationRevision
            )
            if (updated != null) {
                preferences.writeLibrarySyncState(updated)
                acknowledged = true
            }
        }
        return acknowledged
    }

    private fun Preferences.toLibrarySyncState(): LibrarySyncState {
        return LibrarySyncReducer.sanitize(
            LibrarySyncState(
                items = decodeSet(libraryItemsKey, SavedLibraryItem::class.java),
                deltaCursorEventId = this[deltaCursorKey] ?: 0L,
                deltaInitialized = this[deltaInitializedKey] ?: false,
                pendingUpsertKeys = decodeSet(pendingUpsertKeysKey, LibrarySyncKey::class.java),
                pendingDeleteKeys = decodeSet(pendingDeleteKeysKey, LibrarySyncKey::class.java),
                mutationRevision = this[mutationRevisionKey] ?: 0L
            )
        )
    }

    private fun MutablePreferences.writeLibrarySyncState(state: LibrarySyncState) {
        val sanitized = LibrarySyncReducer.sanitize(state)
        this[libraryItemsKey] = sanitized.items.map(gson::toJson).toSet()
        this[deltaCursorKey] = sanitized.deltaCursorEventId
        this[deltaInitializedKey] = sanitized.deltaInitialized
        if (household) {
            remove(pendingUpsertKeysKey)
            remove(pendingDeleteKeysKey)
        } else {
            this[pendingUpsertKeysKey] = sanitized.pendingUpsertKeys.map(gson::toJson).toSet()
            this[pendingDeleteKeysKey] = sanitized.pendingDeleteKeys.map(gson::toJson).toSet()
        }
        this[mutationRevisionKey] = sanitized.mutationRevision
    }

    private fun <T> Preferences.decodeSet(
        key: Preferences.Key<Set<String>>,
        type: Class<T>
    ): List<T> {
        return this[key].orEmpty().mapNotNull { value ->
            runCatching { gson.fromJson(value, type) }.getOrNull()
        }
    }

    private companion object {
        const val FEATURE = "library_preferences"
    }
}
