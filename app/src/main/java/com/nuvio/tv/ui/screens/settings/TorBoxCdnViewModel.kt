package com.nuvio.tv.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.player.PlayerSessionTracker
import com.nuvio.tv.core.torbox.TorBoxCdnClient
import com.nuvio.tv.core.torbox.TorBoxCdnMeasurement
import com.nuvio.tv.core.torbox.TorBoxCdnServer
import com.nuvio.tv.core.torbox.TorBoxCdnState
import com.nuvio.tv.core.torbox.torBoxHomeBase
import com.nuvio.tv.domain.repository.AddonRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import javax.inject.Inject

internal sealed interface TorBoxCdnMessage {
    data class Applied(val selection: String) : TorBoxCdnMessage
    data class ApplyFailed(val reason: String) : TorBoxCdnMessage
    data object PlaybackActive : TorBoxCdnMessage
}

internal data class TorBoxCdnUiState(
    val installed: Boolean = false,
    val loading: Boolean = false,
    val current: TorBoxCdnState? = null,
    val stateError: String? = null,
    val servers: List<TorBoxCdnServer> = emptyList(),
    val serversFailed: Boolean = false,
    val results: Map<String, TorBoxCdnMeasurement> = emptyMap(),
    val testing: Boolean = false,
    val testingRegion: String? = null,
    val applying: String? = null,
    val message: TorBoxCdnMessage? = null
)

@HiltViewModel
class TorBoxCdnViewModel @Inject constructor(
    addonRepository: AddonRepository,
    private val client: TorBoxCdnClient
) : ViewModel() {
    private val guard: StateFlow<HttpUrl?> = addonRepository.getInstalledAddons()
        .map { it.torBoxHomeBase() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val playerOpen: StateFlow<Boolean> = PlayerSessionTracker.isSessionOpen
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _state = MutableStateFlow(TorBoxCdnUiState())
    internal val state: StateFlow<TorBoxCdnUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var testJob: Job? = null
    private var applyJob: Job? = null

    init {
        viewModelScope.launch {
            guard.collect { base ->
                cancelSpeedTest()
                _state.value = TorBoxCdnUiState(installed = base != null)
                if (base != null) refresh()
            }
        }
        viewModelScope.launch {
            // The test competes with playback for bandwidth, so it stops when a player opens.
            playerOpen.filter { it }.collect { if (testJob?.isActive == true) cancelSpeedTest() }
        }
    }

    /** Reads the account CDN and, if not already loaded, TorBox's server list. */
    fun refresh() {
        val base = guard.value ?: return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, stateError = null) }
            val current = runCatching { client.state(base) }
            current.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            _state.update {
                it.copy(
                    loading = false,
                    current = current.getOrNull() ?: it.current,
                    stateError = current.exceptionOrNull()?.message?.ifBlank { null } ?: current.exceptionOrNull()?.javaClass?.simpleName
                )
            }
            if (_state.value.servers.isEmpty()) loadServers()
        }
    }

    private suspend fun loadServers() {
        val servers = runCatching { client.servers() }
        servers.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        _state.update { it.copy(servers = servers.getOrDefault(it.servers), serversFailed = servers.isFailure) }
    }

    fun runSpeedTest() {
        if (testJob?.isActive == true) return
        if (playerOpen.value) {
            _state.update { it.copy(message = TorBoxCdnMessage.PlaybackActive) }
            return
        }
        testJob = viewModelScope.launch {
            if (_state.value.servers.isEmpty()) loadServers()
            val servers = _state.value.servers
            _state.update { it.copy(testing = true, results = emptyMap(), message = null) }
            try {
                for (server in servers) {
                    if (playerOpen.value) break
                    _state.update { it.copy(testingRegion = server.region) }
                    val result = client.measure(server)
                    _state.update { it.copy(results = it.results + (server.region to result)) }
                }
            } finally {
                _state.update { it.copy(testing = false, testingRegion = null) }
            }
        }
    }

    fun cancelSpeedTest() {
        testJob?.cancel()
        testJob = null
        _state.update { it.copy(testing = false, testingRegion = null) }
    }

    fun select(selection: String) {
        val base = guard.value ?: return
        if (applyJob?.isActive == true) return
        cancelSpeedTest()
        applyJob = viewModelScope.launch {
            _state.update { it.copy(applying = selection, message = null) }
            val result = runCatching { client.select(base, selection) }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            _state.update {
                it.copy(
                    applying = null,
                    current = result.getOrNull() ?: it.current,
                    stateError = if (result.isSuccess) null else it.stateError,
                    message = result.fold(
                        onSuccess = { state -> TorBoxCdnMessage.Applied(state.selection ?: selection) },
                        onFailure = { error -> TorBoxCdnMessage.ApplyFailed(error.message?.ifBlank { null } ?: error.javaClass.simpleName) }
                    )
                )
            }
            // TorBox may have stored something else; show what it reports now.
            if (result.isFailure) refresh()
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }
}
