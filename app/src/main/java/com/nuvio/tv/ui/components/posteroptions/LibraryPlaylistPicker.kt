package com.nuvio.tv.ui.components.posteroptions

import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.LibraryListTab
import com.nuvio.tv.domain.model.ListMembershipChanges
import com.nuvio.tv.domain.repository.LibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class PlaylistPickerState(
    val input: LibraryEntryInput,
    val tabs: List<LibraryListTab> = emptyList(),
    val membership: Map<String, Boolean> = emptyMap(),
    val loaded: Boolean = false,
    val creating: Boolean = false,
    val submittingName: Boolean = false,
    val error: Exception? = null
)

internal class LibraryPlaylistPicker(
    private val repository: LibraryRepository,
    private val activeProfileId: StateFlow<Int>,
    private val scope: CoroutineScope
) {
    private class Edit(val key: String, val selected: Boolean)

    private class Session(val input: LibraryEntryInput, val profileId: Int) {
        var saved = emptyMap<String, Boolean>()
        val pending = mutableListOf<Edit>()

        fun membership() = saved + pending.associate { it.key to it.selected }
    }

    private val _state = MutableStateFlow<PlaylistPickerState?>(null)
    val state = _state.asStateFlow()
    private val backgroundErrors = Channel<Exception>(Channel.BUFFERED)
    val errors = backgroundErrors.receiveAsFlow()
    // Reopening the picker reads after writes already accepted for the previous dialog.
    private val operations = Mutex()
    private var session: Session? = null
    private var loading: Job? = null

    init {
        scope.launch {
            activeProfileId.collect { id ->
                if (session?.let { it.profileId != id } == true) dismiss()
            }
        }
    }

    fun toggleWatchLater(input: LibraryEntryInput) {
        val profile = activeProfileId.value
        write(profile) {
            try {
                repository.toggleLocalWatchLater(input)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (activeProfileId.value == profile) backgroundErrors.trySend(error)
            }
        }
    }

    fun open(input: LibraryEntryInput) {
        if (session != null) return
        session = Session(input, activeProfileId.value)
        _state.value = PlaylistPickerState(input)
        load()
    }

    fun load() {
        val title = session ?: return
        if (_state.value?.loaded == true || loading?.isActive == true) return
        update(title) { it.copy(error = null) }
        loading = scope.launch {
            operations.withLock {
                if (title.profileId != activeProfileId.value) return@withLock
                try {
                    val tabs = repository.localListTabs.first()
                    title.saved = repository.getLocalMembershipSnapshot(title.input).listMembership
                    update(title) { it.copy(tabs = tabs, membership = title.membership(), loaded = true) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    update(title) { it.copy(error = error) }
                }
            }
        }
    }

    fun toggle(key: String) {
        val title = session ?: return
        val current = _state.value ?: return
        if (title.profileId != activeProfileId.value || current.creating || current.tabs.none { it.key == key }) return
        val edit = Edit(key, current.membership[key] != true)
        title.pending += edit
        update(title) { it.copy(membership = title.membership(), error = null) }
        write(title.profileId) { persist(title, edit) }
    }

    private suspend fun persist(title: Session, edit: Edit) {
        if (title.profileId != activeProfileId.value) return
        try {
            val change = mapOf(edit.key to edit.selected)
            repository.applyLocalMembershipChanges(title.input, ListMembershipChanges(change))
            title.saved = title.saved + change
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            report(title, error)
        } finally {
            title.pending.remove(edit)
            update(title) { it.copy(membership = title.membership()) }
        }
    }

    fun setCreating(creating: Boolean) {
        val title = session ?: return
        update(title) {
            if (it.loaded && !it.submittingName) it.copy(creating = creating, error = null) else it
        }
    }

    fun create(name: String) {
        val title = session ?: return
        val current = _state.value ?: return
        if (!current.creating || current.submittingName || name.isBlank()) return
        update(title) { it.copy(submittingName = true, error = null) }
        write(title.profileId) {
            try {
                val tab = repository.createLocalPlaylistForItem(name.trim(), title.input)
                title.saved = title.saved + (tab.key to true)
                update(title) {
                    it.copy(tabs = it.tabs + tab, membership = title.membership(), creating = false, submittingName = false)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                update(title) { it.copy(submittingName = false) }
                report(title, error)
            }
        }
    }

    // Finish accepted local DataStore writes even if Back immediately leaves the owning screen.
    // Starting inline also places rapid presses on the mutex in input order.
    private fun write(profile: Int, action: suspend () -> Unit) {
        if (!scope.isActive) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                operations.withLock {
                    if (activeProfileId.value == profile) action()
                }
            }
        }
    }

    fun dismiss() {
        loading?.cancel()
        loading = null
        session = null
        _state.value = null
    }

    private fun update(title: Session, transform: (PlaylistPickerState) -> PlaylistPickerState) {
        if (session === title && title.profileId == activeProfileId.value) {
            _state.value = _state.value?.let(transform)
        }
    }

    private fun report(title: Session, error: Exception) {
        if (title.profileId != activeProfileId.value) return
        if (session === title) update(title) { it.copy(error = error) }
        else backgroundErrors.trySend(error)
    }
}
