package com.nuvio.tv.domain.repository

import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.LibraryListTab
import com.nuvio.tv.domain.model.LibrarySourceMode
import com.nuvio.tv.domain.model.ListMembershipChanges
import com.nuvio.tv.domain.model.ListMembershipSnapshot
import com.nuvio.tv.domain.model.LibraryListPrivacy
import com.nuvio.tv.core.tracking.TrackingMembershipApplyResult
import com.nuvio.tv.core.tracking.TrackingProviderId
import kotlinx.coroutines.flow.Flow

interface LibraryRepository {
    val sourceMode: Flow<LibrarySourceMode>
    val isSyncing: Flow<Boolean>
    val localLibraryItems: Flow<List<LibraryEntry>>
    val localListTabs: Flow<List<LibraryListTab>>
    val libraryItems: Flow<List<LibraryEntry>>
    val listTabs: Flow<List<LibraryListTab>>
    val membershipListTabs: Flow<List<LibraryListTab>>

    fun observeLocalMembership(item: LibraryEntryInput): Flow<Set<String>>
    suspend fun toggleLocalWatchLater(item: LibraryEntryInput)
    suspend fun getLocalMembershipSnapshot(item: LibraryEntryInput): ListMembershipSnapshot
    suspend fun applyLocalMembershipChanges(item: LibraryEntryInput, changes: ListMembershipChanges)

    fun isInLibrary(itemId: String, itemType: String): Flow<Boolean>
    fun isInLibrary(item: LibraryEntryInput): Flow<Boolean>
    fun isInWatchlist(itemId: String, itemType: String): Flow<Boolean>

    suspend fun toggleDefault(
        item: LibraryEntryInput,
        confirmedRemovalProviders: Set<TrackingProviderId> = emptySet()
    ): TrackingMembershipApplyResult
    suspend fun getMembershipSnapshot(item: LibraryEntryInput): ListMembershipSnapshot
    suspend fun applyMembershipChanges(
        item: LibraryEntryInput,
        changes: ListMembershipChanges,
        confirmedRemovalProviders: Set<TrackingProviderId> = emptySet()
    ): TrackingMembershipApplyResult

    suspend fun createLocalPlaylist(name: String): LibraryListTab
    suspend fun createLocalPlaylistForItem(name: String, item: LibraryEntryInput): LibraryListTab

    suspend fun createPersonalList(
        name: String,
        description: String?,
        privacy: LibraryListPrivacy,
        source: LibrarySourceMode
    )

    suspend fun updatePersonalList(
        listId: String,
        name: String,
        description: String?,
        privacy: LibraryListPrivacy,
        source: LibrarySourceMode
    )

    suspend fun deletePersonalList(listId: String, source: LibrarySourceMode)
    suspend fun reorderPersonalLists(orderedListIds: List<String>, source: LibrarySourceMode)
    suspend fun refreshNow()
}
