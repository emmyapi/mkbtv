package com.nuvio.tv.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.Gson
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tracking.LOCAL_LIBRARY_LIST_KEY
import com.nuvio.tv.domain.model.LocalPlaylist
import com.nuvio.tv.domain.model.NativeLibraryReply
import com.nuvio.tv.domain.model.NativeLibrarySnapshot
import com.nuvio.tv.domain.model.NativeLibraryIdentity
import com.nuvio.tv.domain.model.nativeIdentity
import com.nuvio.tv.domain.model.MovieDistributionDates
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePlaylistPreferencesTest {
    private val active = MutableStateFlow(1)
    private val profiles = mockk<ProfileManager> { every { activeProfileId } returns active }
    private val backingStores = listOf(MemoryPreferences(), MemoryPreferences())
    private val factory = mockk<ProfileDataStoreFactory> {
        every { get(1, "library_preferences") } returns backingStores[0]
        every { get(2, "library_preferences") } returns backingStores[1]
    }
    private val legacy = SavedLibraryItem(
        id = "tt0001", type = "movie", name = "Film", poster = null, posterShape = PosterShape.POSTER,
        background = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), addonBaseUrl = null, addedAt = 17
    )

    private fun openStore(household: Boolean = false) = LibraryPreferences(factory, profiles, household)

    @Test
    fun legacyRowsAndCustomMembershipsSurviveReopeningRenamingAndProfileSwitches() = runTest {
        backingStores.first().edit { it[stringSetPreferencesKey("library_items")] = setOf(Gson().toJson(legacy)) }

        val store = openStore(household = true)
        assertEquals(mapOf(LOCAL_LIBRARY_LIST_KEY to 17L), store.libraryItems.first().single().memberships)
        val playlist = store.createPlaylist("  Family  ", 1)
        assertEquals("Family", playlist.name)
        val knownDates = MovieDistributionDates(
            cinemaDate = "2025-03-01", homeDate = "2025-05-01",
            plannedHomeDate = "2099-06-01", confirmedHomeDate = "2025-05-01"
        )
        store.editMemberships(legacy.copy(movieDistributionDates = knownDates), 1) { mapOf(playlist.key to true) }
        val customOnly = legacy.copy(id = "tt0002", type = "series")
        store.editMemberships(customOnly, 1) { mapOf(playlist.key to true) }
        store.renamePlaylist(playlist.key, "Weekend", 1)
        val dates = store.getAllItems().associate { it.id to it.memberships }
        store.orderPlaylistPair(1, playlist.key, NativeLibraryIdentity("imdb:" + legacy.id, "movie"), customOnly.nativeIdentity())

        val reopened = openStore(household = true)
        val move = reopened.nativeRequest(1).operations.last()
        assertEquals("orderPair", move.kind)
        assertEquals(legacy.id to customOnly.id, move.before?.id to move.after?.id)
        assertEquals("Weekend", reopened.playlists.first().single().name)
        assertEquals(knownDates, reopened.getAllItems().single { it.id == legacy.id }.movieDistributionDates)
        assertEquals(mapOf(legacy.id to mapOf(playlist.key to 0), customOnly.id to mapOf(playlist.key to 1)),
            reopened.getAllItems().associate { it.id to it.playlistRanks })
        assertEquals(dates, reopened.getAllItems().associate { it.id to it.memberships })
        assertTrue(reopened.membershipSnapshot(legacy.id, legacy.type, 1).values.all { it })
        active.value = 2
        assertTrue(reopened.playlists.first().isEmpty())
        assertTrue(reopened.libraryItems.first().isEmpty())

        active.value = 1
        reopened.deletePlaylist(playlist.key, 1)
        assertTrue(reopened.playlists.first().isEmpty())
        val retained = reopened.libraryItems.first().single()
        assertEquals(legacy.id, retained.id)
        assertTrue(retained.playlistRanks.isNullOrEmpty())
        assertEquals(mapOf(LOCAL_LIBRARY_LIST_KEY to 17L), retained.memberships)
        assertFalse(runCatching { reopened.deletePlaylist(LOCAL_LIBRARY_LIST_KEY, 1) }.isSuccess)
    }

    @Test
    fun localReorderRequiresTheCurrentPermutationAndOnlyWritesListOrder() = runTest {
        val store = openStore()
        val family = store.createPlaylist("Family", 1)
        val movies = store.createPlaylist("Films", 1)
        val other = store.createPlaylist("Other profile", 2)
        store.editMemberships(legacy, 1) { mapOf(family.key to true, movies.key to true) }
        val saved = store.getSyncState(1)

        val reordered = listOf(movies, family)
        store.reorderPlaylists(reordered.map { it.key }, 1)
        val invalid = listOf(
            listOf(family.key), listOf(family.key, family.key),
            listOf(family.key, other.key), listOf(family.key, LOCAL_LIBRARY_LIST_KEY)
        )
        for (keys in invalid) {
            assertTrue(runCatching { store.reorderPlaylists(keys, 1) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(reordered, openStore().playlists.first())
        assertEquals(saved, store.getSyncState(1))
        active.value = 2
        assertEquals(listOf(other), store.playlists.first())
    }

    @Test
    fun bothPublicIdsAddressTheSameMembershipAndTheOriginalCloudDeleteKey() = runTest {
        val store = openStore()
        val family = store.createPlaylist("Family", 1)
        val tmdb = legacy.copy(id = "tmdb:42")
        val imdb = legacy.copy(id = "imdb:tt0001", tmdbId = 42)
        for ((saved, alternate) in listOf(tmdb to imdb, imdb to tmdb)) {
            store.addItem(saved, 1)
            val indicator = store.observeMembership(alternate.id, alternate.type, alternate.imdbId, alternate.tmdbId).first()
            val snapshot = store.membershipSnapshot(alternate.id, alternate.type, 1, alternate.imdbId, alternate.tmdbId)
            assertEquals(setOf(LOCAL_LIBRARY_LIST_KEY), indicator)
            assertEquals(indicator, snapshot.filterValues { it }.keys)
            store.editMemberships(alternate, 1) { mapOf(family.key to true) }
            val stored = store.getAllItems().single()
            assertEquals(saved.id, stored.id)
            assertEquals(17L, stored.addedAt)
            assertEquals(store.observeMembership("tt0001", "movie").first(), stored.memberships.keys)
            assertTrue(store.observeMembership("tt0001", "series").first().isEmpty())

            store.editMemberships(alternate, 1) { mapOf(family.key to false, LOCAL_LIBRARY_LIST_KEY to false) }
            val state = store.getSyncState(1)
            assertTrue(state.items.isEmpty())
            assertEquals(listOf(saved.id), state.pendingDeleteKeys.map { it.contentId })
            assertTrue(store.acknowledgePush(1, state.mutationRevision))
        }
    }

    @Test
    fun serverCopiesAndAmbiguousPublicAliasesNeverEditAnotherSourceRow() = runTest {
        val store = openStore()
        val server1 = legacy.copy(id = "srv1:home:1", imdbId = "tt0001")
        val server2 = legacy.copy(id = "srv1:work:1", imdbId = "tt0001")
        store.addItem(server1, 1)
        assertTrue(store.observeMembership(server2.id, "movie", server2.imdbId).first().isEmpty())
        assertTrue(store.observeMembership("tt0001", "movie").first().isEmpty())
        store.addItem(server2, 1)
        store.addItem(legacy, 1)
        assertEquals(setOf(legacy.id, server1.id, server2.id), store.getAllItems().map { it.id }.toSet())

        // Existing versions could already have multiple source rows with the same public alias.
        val twins = listOf(legacy.copy(id = "tmdb:11", imdbId = "tt2000"), legacy.copy(id = "tmdb:12", imdbId = "tt2000"))
        backingStores[0].edit { it[stringSetPreferencesKey("library_items")] = twins.map(Gson()::toJson).toSet() }
        val ambiguous = legacy.copy(id = "tt2000")
        assertTrue(store.observeMembership(ambiguous.id, "movie").first().isEmpty())
        assertTrue(runCatching {
            store.editMemberships(ambiguous, 1) { mapOf(LOCAL_LIBRARY_LIST_KEY to false) }
        }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(twins.map { it.id }.toSet(), store.getAllItems().map { it.id }.toSet())

        store.editMemberships(twins[0], 1) { mapOf(LOCAL_LIBRARY_LIST_KEY to false) }
        assertEquals(twins[1].id, store.getAllItems().single().id)
        assertEquals(setOf(LOCAL_LIBRARY_LIST_KEY), store.observeMembership(ambiguous.id, "movie").first())
        assertTrue(store.observeMembership(ambiguous.id, "movie", tmdbId = 99).first().isEmpty())
    }

    @Test
    fun householdUpgradeJournalsExistingRowsAndEveryNativeEditAtomicallyAcrossRestarts() = runTest {
        val old = openStore()
        old.addItem(legacy, 1)
        val oldList = old.createPlaylist("Family", 1)
        old.editMemberships(legacy, 1) { mapOf(oldList.key to true) }
        val original = old.getAllItems().single()
        val store = openStore(household = true)
        val created = store.createPlaylist("New", 1)
        store.renamePlaylist(oldList.key, "Updated", 1)
        store.reorderPlaylists(listOf(created.key, oldList.key), 1)
        store.editMemberships(legacy, 1) { mapOf(created.key to true, LOCAL_LIBRARY_LIST_KEY to false) }
        store.deletePlaylist(oldList.key, 1)

        val request = store.nativeRequest(1)
        assertEquals(listOf("seedList", "seedItem", "create", "rename", "reorder", "editItem", "delete"),
            request.operations.map { it.kind })
        assertEquals(original, request.operations[1].item)
        assertEquals(original.memberships, request.operations[1].add)
        assertEquals(setOf(created.key), request.operations[5].add?.keys)
        assertEquals(listOf(LOCAL_LIBRARY_LIST_KEY), request.operations[5].remove)
        assertTrue(request.includeSnapshot)
        assertFalse(store.getSyncState(1).hasPendingMutations)
        assertEquals(request, openStore(household = true).nativeRequest(1))
        assertTrue(store.nativeRequest(2).operations.isEmpty())

        val acknowledged = request.operations.map { it.id }
        val oldReply = NativeLibraryReply(1, "r1", acknowledged, NativeLibrarySnapshot(listOf(created), store.getAllItems()))
        assertTrue(runCatching { store.acceptNativeReply(request, oldReply.copy(profile = 2)) }.isFailure)
        assertEquals(request, store.nativeRequest(1))
        val concurrent = store.createPlaylist("While HTTP was running", 1)
        assertFalse(store.acceptNativeReply(request, oldReply))
        assertEquals(listOf(created, concurrent), store.playlists.first())
        val next = store.nativeRequest(1)
        assertEquals(listOf(concurrent.key), next.operations.map { it.key })
        val fromOtherTV = created.copy(name = "Edited elsewhere")
        val reply = NativeLibraryReply(1, "r2", next.operations.map { it.id },
            NativeLibrarySnapshot(listOf(concurrent, fromOtherTV), listOf(original.copy(playlistAddedAt = mapOf(created.key to 12L)))))
        assertTrue(store.acceptNativeReply(next, reply))
        val reopened = openStore(household = true)
        assertEquals("r2", reopened.nativeRequest(1).revision)
        assertTrue(reopened.nativeRequest(1).operations.isEmpty())
        assertEquals(reply.snapshot!!.playlists, reopened.playlists.first())
        assertEquals(reply.snapshot.items, reopened.getAllItems())
    }

    @Test
    fun reusedProfileRejectsItsOldSessionAndRestoresOnlyTheFreshSnapshot() = runTest {
        val store = openStore(household = true)
        val stale = store.nativeRequest(2)
        backingStores[1].edit { it.clear() }
        val request = store.nativeRequest(2)
        val oldReply = NativeLibraryReply(2, "old", emptyList(), NativeLibrarySnapshot(emptyList(), listOf(legacy)))
        assertTrue(runCatching { store.acceptNativeReply(stale, oldReply) }.isFailure)
        assertTrue(store.getAllItems(2).isEmpty())
        val list = LocalPlaylist("local:playlist:example", "Weekend")
        val empty = list.copy(key = "local:playlist:second", name = "Empty")
        val dated = legacy.copy(playlistAddedAt = mapOf(LOCAL_LIBRARY_LIST_KEY to 17L, list.key to 99L),
            poster = "original-poster", logo = "original-logo", imdbId = "tt0001", tmdbId = 42,
            movieDistributionDates = MovieDistributionDates("2025-05-01", "2025-06-09"))
        val snapshot = NativeLibrarySnapshot(listOf(list, empty), listOf(dated))
        assertTrue(store.acceptNativeReply(request, NativeLibraryReply(2, "r1", emptyList(), snapshot)))
        assertTrue(store.playlists.first().isEmpty())
        assertTrue(store.libraryItems.first().isEmpty())
        active.value = 2
        val poll = store.nativeRequest(2)
        assertTrue(store.acceptNativeReply(poll, NativeLibraryReply(2, "r1", emptyList(), null)))
        assertEquals(snapshot.playlists, store.playlists.first())
        assertEquals(snapshot.items, store.libraryItems.first())
    }

    @Test
    fun creatingPlaylistForTitleCommitsBothOrNeitherToTheSameProfile() = runTest {
        val store = openStore(household = true)
        val invalid = runCatching { store.createPlaylist("Invalid", 1, legacy.copy(id = "")) }
        assertTrue(invalid.isFailure)
        assertTrue(store.playlists.first().isEmpty())
        assertTrue(store.nativeRequest(1).operations.isEmpty())
        val list = store.createPlaylist("Weekend", 2, legacy)
        val op = store.nativeRequest(2).operations.single()
        assertEquals("createWithItem", op.kind)
        assertEquals(list.key, op.key)
        assertEquals(mapOf(list.key to 17L), op.add)
        assertTrue(store.playlists.first().isEmpty())
        active.value = 2
        assertEquals(listOf(list), store.playlists.first())
        assertEquals(mapOf(list.key to 17L), store.libraryItems.first().single().memberships)
    }

    private class MemoryPreferences : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }
}
