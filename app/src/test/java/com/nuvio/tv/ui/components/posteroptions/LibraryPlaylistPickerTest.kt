package com.nuvio.tv.ui.components.posteroptions

import com.nuvio.tv.core.tracking.LOCAL_LIBRARY_LIST_KEY
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.LibraryListTab
import com.nuvio.tv.domain.model.ListMembershipChanges
import com.nuvio.tv.domain.model.ListMembershipSnapshot
import com.nuvio.tv.domain.repository.LibraryRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryPlaylistPickerTest {
    private val item = LibraryEntryInput("tt123", "movie", "A movie")
    private val watchLater = LibraryListTab(LOCAL_LIBRARY_LIST_KEY, "Watch Later", LibraryListTab.Type.WATCHLIST)
    private val first = LibraryListTab("local:playlist:1", "Classics", LibraryListTab.Type.PERSONAL)
    private val second = LibraryListTab("local:playlist:2", "Family", LibraryListTab.Type.PERSONAL)
    private val repository = mockk<LibraryRepository>()
    private val profileId = MutableStateFlow(1)
    private val tabs = MutableStateFlow(listOf(watchLater, first, second))
    private val saved = mutableSetOf<String>()
    private val writes = mutableListOf<Map<String, Boolean>>()

    private fun TestScope.open(vararg selected: String): LibraryPlaylistPicker {
        saved.addAll(selected)
        every { repository.localListTabs } returns tabs
        coEvery { repository.getLocalMembershipSnapshot(item) } coAnswers {
            ListMembershipSnapshot(saved.associateWith { true })
        }
        coEvery { repository.applyLocalMembershipChanges(item, any()) } coAnswers {
            val edit = secondArg<ListMembershipChanges>().desiredMembership
            writes.add(edit)
            edit.forEach { (key, selected) -> if (selected) saved.add(key) else saved.remove(key) }
        }
        return LibraryPlaylistPicker(repository, profileId, backgroundScope).also {
            it.open(item)
            runCurrent()
        }
    }

    @Test
    fun openingShowsActualNativeMembershipAndBackWithoutEditingWritesNothing() = runTest {
        val picker = open(first.key)
        val state = requireNotNull(picker.state.value)
        assertEquals(listOf(watchLater, first, second), state.tabs)
        assertEquals(mapOf(first.key to true), state.membership)
        picker.toggle("simkl:status:completed")
        picker.dismiss()
        runCurrent()
        assertNull(picker.state.value)
        assertTrue(writes.isEmpty())
        coVerify(exactly = 0) { repository.getMembershipSnapshot(any()) }
    }

    @Test
    fun everyOkAutosavesOnlyThatListAndLastRemovalDoesNotDefaultToWatchLater() = runTest {
        val picker = open(first.key)
        picker.toggle(second.key)
        runCurrent()
        assertEquals(setOf(first.key, second.key), saved)
        picker.toggle(first.key)
        picker.toggle(second.key)
        runCurrent()
        assertEquals(emptySet<String>(), saved)
        assertEquals(listOf(mapOf(second.key to true), mapOf(first.key to false), mapOf(second.key to false)), writes)
        assertNotNull(picker.state.value)
    }

    @Test
    fun shortOkAndOpeningPickerShareWriteOrder() = runTest {
        val picker = open(first.key)
        picker.dismiss()
        val allowWrite = CompletableDeferred<Unit>()
        coEvery { repository.toggleLocalWatchLater(item) } coAnswers {
            allowWrite.await()
            if (!saved.remove(watchLater.key)) saved.add(watchLater.key)
            Unit
        }
        picker.toggleWatchLater(item)
        picker.open(item)
        runCurrent()
        assertFalse(requireNotNull(picker.state.value).loaded)
        allowWrite.complete(Unit)
        runCurrent()
        assertEquals(mapOf(first.key to true, watchLater.key to true), picker.state.value?.membership)
        picker.dismiss()
        picker.toggleWatchLater(item)
        runCurrent()
        assertEquals(setOf(first.key), saved)
        assertTrue(writes.isEmpty())
        coVerify(exactly = 2) { repository.toggleLocalWatchLater(item) }
    }

    @Test
    fun rapidEditsFinishInOrderAcrossBackAndImmediateReopen() = runTest {
        val picker = open(first.key)
        val allowWrite = CompletableDeferred<Unit>()
        coEvery { repository.applyLocalMembershipChanges(item, ListMembershipChanges(mapOf(watchLater.key to true))) } coAnswers {
            allowWrite.await()
            writes += mapOf(watchLater.key to true)
            saved += watchLater.key
        }
        picker.toggle(watchLater.key)
        runCurrent()
        picker.toggle(second.key)
        picker.toggle(watchLater.key)
        assertEquals(false, picker.state.value?.membership?.get(watchLater.key))
        picker.dismiss()
        assertNull(picker.state.value)
        picker.open(item)
        runCurrent()
        allowWrite.complete(Unit)
        runCurrent()
        assertEquals(listOf(mapOf(watchLater.key to true), mapOf(second.key to true), mapOf(watchLater.key to false)), writes)
        assertEquals(setOf(first.key, second.key), saved)
        assertEquals(saved.associateWith { true }, picker.state.value?.membership)
    }

    @Test
    fun closingTheScreenAlsoFinishesTheAlreadyAcceptedWrites() = runTest {
        open().dismiss()
        val screen = Job()
        val picker = LibraryPlaylistPicker(repository, profileId, CoroutineScope(backgroundScope.coroutineContext + screen))
        picker.open(item)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        coEvery { repository.applyLocalMembershipChanges(item, ListMembershipChanges(mapOf(first.key to true))) } coAnswers {
            gate.await()
            saved += first.key
        }
        picker.toggle(first.key)
        picker.toggle(second.key)
        picker.dismiss()
        screen.cancel()
        gate.complete(Unit)
        runCurrent()
        assertEquals(setOf(first.key, second.key), saved)
    }

    @Test
    fun failureRollsBackOnlyFailedEditAndRetainsLaterChoices() = runTest {
        val picker = open(first.key)
        val failure = IllegalStateException("Storage unavailable")
        val gate = CompletableDeferred<Unit>()
        coEvery { repository.applyLocalMembershipChanges(item, ListMembershipChanges(mapOf(first.key to false))) } coAnswers {
            gate.await()
            throw failure
        }
        picker.toggle(first.key)
        picker.toggle(second.key)
        gate.complete(Unit)
        runCurrent()
        assertEquals(failure, picker.state.value?.error)
        assertEquals(mapOf(first.key to true, second.key to true), picker.state.value?.membership)
        assertEquals(setOf(first.key, second.key), saved)
    }

    @Test
    fun creatingAPlaylistSavesTheTitleEvenWhenBackClosesBeforeCreationFinishes() = runTest {
        val picker = open(first.key)
        val created = LibraryListTab("local:playlist:3", "Weekend", LibraryListTab.Type.PERSONAL)
        val allowCreate = CompletableDeferred<Unit>()
        coEvery { repository.createLocalPlaylistForItem("Weekend", item) } coAnswers {
            allowCreate.await()
            saved += created.key
            tabs.value += created
            created
        }
        picker.setCreating(true)
        picker.create(" Weekend ")
        picker.create("Weekend")
        runCurrent()
        picker.dismiss()
        allowCreate.complete(Unit)
        runCurrent()
        assertEquals(setOf(first.key, created.key), saved)
        assertTrue(writes.isEmpty())
        coVerify(exactly = 1) { repository.createLocalPlaylistForItem("Weekend", item) }
        assertNull(picker.state.value)
    }

    @Test
    fun failedCreateKeepsTheNameEditorOpenAndRetryAddsTheTitle() = runTest {
        val picker = open(first.key)
        val created = LibraryListTab("local:playlist:3", "Weekend", LibraryListTab.Type.PERSONAL)
        coEvery { repository.createLocalPlaylistForItem("Weekend", item) } throws IllegalStateException("Disk full")
        picker.setCreating(true)
        picker.create(" Weekend ")
        runCurrent()
        val state = requireNotNull(picker.state.value)
        assertTrue(state.creating)
        assertFalse(state.submittingName)
        assertFalse(created in state.tabs)
        assertNotNull(state.error)
        coEvery { repository.createLocalPlaylistForItem("Weekend", item) } coAnswers {
            saved += created.key
            tabs.value += created
            created
        }
        picker.create(" Weekend ")
        runCurrent()
        assertFalse(requireNotNull(picker.state.value).creating)
        assertEquals(true, picker.state.value?.membership?.get(created.key))
        assertEquals(setOf(first.key, created.key), saved)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun loadFailureAllowsRetryAndCancellingAnOldLoadCannotReplaceTheNextDialog() = runTest {
        val picker = open()
        picker.dismiss()
        coEvery { repository.getLocalMembershipSnapshot(item) } throws IllegalStateException("Storage unavailable")
        picker.open(item)
        runCurrent()
        assertNotNull(picker.state.value?.error)
        picker.toggle(first.key)
        val read = CompletableDeferred<ListMembershipSnapshot>()
        coEvery { repository.getLocalMembershipSnapshot(item) } coAnswers { read.await() }
        picker.load()
        runCurrent()
        picker.dismiss()
        val other = item.copy(itemId = "tt456")
        coEvery { repository.getLocalMembershipSnapshot(other) } returns ListMembershipSnapshot(mapOf(second.key to true))
        picker.open(other)
        read.complete(ListMembershipSnapshot())
        runCurrent()
        assertEquals(other, picker.state.value?.input)
        assertEquals(mapOf(second.key to true), picker.state.value?.membership)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun backgroundFailureIsReportedAfterBackAndQueuedEditsNeverChangeTheNextProfile() = runTest {
        val picker = open()
        val failure = IllegalStateException("Disk full")
        val gate = CompletableDeferred<Unit>()
        coEvery { repository.applyLocalMembershipChanges(item, ListMembershipChanges(mapOf(first.key to true))) } coAnswers {
            gate.await()
            throw failure
        }
        picker.toggle(first.key)
        picker.dismiss()
        gate.complete(Unit)
        runCurrent()
        assertEquals(failure, picker.errors.first())
        picker.open(item)
        runCurrent()
        val inProgress = CompletableDeferred<Unit>()
        coEvery { repository.applyLocalMembershipChanges(item, ListMembershipChanges(mapOf(first.key to true))) } coAnswers {
            inProgress.await()
        }
        picker.toggle(first.key)
        picker.toggle(second.key)
        profileId.value = 2
        inProgress.complete(Unit)
        runCurrent()
        assertNull(picker.state.value)
        assertTrue(writes.isEmpty())
    }
}
