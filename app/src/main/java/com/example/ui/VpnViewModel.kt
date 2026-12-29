package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.PublicIpInfo
import com.example.data.ServerSortMode
import com.example.data.VpnGateRepository
import com.example.data.VpnServer
import com.example.vpn.TvOpenVpnService
import com.example.vpn.VpnConnectCandidate
import com.example.vpn.VpnConnectionStatus
import com.example.vpn.VpnFailoverQueue
import com.example.vpn.VpnRuntimeSnapshot
import com.example.vpn.VpnRuntimeState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CountryFilterOption(
    val code: String,
    val label: String,
    val count: Int,
)

data class MainUiState(
    val servers: List<VpnServer> = emptyList(),
    val filteredServers: List<VpnServer> = emptyList(),
    val countries: List<CountryFilterOption> = emptyList(),
    val selectedCountryCode: String = ALL_COUNTRIES_CODE,
    val sortMode: ServerSortMode = ServerSortMode.LATENCY,
    val selectedServerId: String? = null,
    val isLoadingServers: Boolean = false,
    val isMeasuringLatency: Boolean = false,
    val serverLoadError: String? = null,
    val publicIpInfo: PublicIpInfo = PublicIpInfo(isLoading = true),
    val vpnSnapshot: VpnRuntimeSnapshot = VpnRuntimeSnapshot(),
    val showLogsDialog: Boolean = false,
) {
    val selectedServer: VpnServer?
        get() = servers.firstOrNull { it.id == selectedServerId }
            ?: filteredServers.firstOrNull()
            ?: servers.firstOrNull()

    companion object {
        const val ALL_COUNTRIES_CODE = "ALL"
    }
}

class VpnViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = VpnGateRepository(application.applicationContext)

    private val _uiState = MutableStateFlow(
        MainUiState(
            sortMode = repository.getSavedSortMode(),
            selectedServerId = repository.getLastSelectedServerId(),
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var latencyJob: Job? = null

    init {
        observeVpnRuntime()
        refreshPublicIp()
        refreshServers()
    }

    private fun observeVpnRuntime() {
        viewModelScope.launch {
            VpnRuntimeState.state.collect { snapshot ->
                _uiState.update { it.copy(vpnSnapshot = snapshot) }
            }
        }
        viewModelScope.launch {
            VpnRuntimeState.state
                .map { it.status }
                .distinctUntilChanged()
                .collect { status ->
                    if (status == VpnConnectionStatus.CONNECTED || status == VpnConnectionStatus.DISCONNECTED) {
                        delay(1_800L)
                        refreshPublicIp()
                    }
                }
        }
    }

    fun refreshServers() {
        if (_uiState.value.isLoadingServers) return
        _uiState.update { it.copy(isLoadingServers = true, serverLoadError = null) }
        viewModelScope.launch {
            val result = repository.fetchServers()
            result.onSuccess { list ->
                _uiState.update { current ->
                    val preferredId = current.selectedServerId
                        ?.takeIf { id -> list.any { it.id == id } }
                        ?: list.minByOrNull { it.effectivePingMs }?.id
                    val countries = buildCountryOptions(list)
                    val activeCountry = if (
                        current.selectedCountryCode == MainUiState.ALL_COUNTRIES_CODE ||
                        countries.any { it.code == current.selectedCountryCode }
                    ) {
                        current.selectedCountryCode
                    } else {
                        MainUiState.ALL_COUNTRIES_CODE
                    }
                    val filtered = filterAndSort(list, activeCountry, current.sortMode)
                    current.copy(
                        servers = list,
                        filteredServers = filtered,
                        countries = countries,
                        selectedCountryCode = activeCountry,
                        selectedServerId = preferredId,
                        isLoadingServers = false,
                        serverLoadError = null,
                    )
                }
                VpnRuntimeState.appendLog("Loaded ${list.size} VPNGate OpenVPN relays")
                startLatencyMeasurement()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingServers = false,
                        serverLoadError = err.message ?: "Failed to load VPNGate server list",
                    )
                }
                VpnRuntimeState.appendLog("Server fetch failed: ${err.message}")
            }
        }
    }

    fun startLatencyMeasurement() {
        val currentServers = _uiState.value.servers
        if (currentServers.isEmpty()) return
        latencyJob?.cancel()
        _uiState.update { it.copy(isMeasuringLatency = true) }
        latencyJob = viewModelScope.launch {
            repository.measureLatencies(currentServers) { rttMap ->
                _uiState.update { state ->
                    val updated = state.servers.map { srv ->
                        val rtt = rttMap[srv.id]
                        if (rtt != null) srv.copy(measuredLatencyMs = rtt) else srv
                    }
                    state.copy(
                        servers = updated,
                        filteredServers = filterAndSort(
                            updated,
                            state.selectedCountryCode,
                            state.sortMode,
                        ),
                    )
                }
            }
            _uiState.update { it.copy(isMeasuringLatency = false) }
            VpnRuntimeState.appendLog("Latency sweep finished")
        }
    }

    fun refreshPublicIp() {
        _uiState.update { it.copy(publicIpInfo = it.publicIpInfo.copy(isLoading = true, error = null)) }
        viewModelScope.launch {
            val info = repository.fetchPublicIp()
            _uiState.update { it.copy(publicIpInfo = info) }
        }
    }

    fun selectCountry(countryCode: String) {
        _uiState.update { state ->
            state.copy(
                selectedCountryCode = countryCode,
                filteredServers = filterAndSort(state.servers, countryCode, state.sortMode),
            )
        }
    }

    fun selectSortMode(mode: ServerSortMode) {
        repository.saveSortMode(mode)
        _uiState.update { state ->
            state.copy(
                sortMode = mode,
                filteredServers = filterAndSort(state.servers, state.selectedCountryCode, mode),
            )
        }
    }

    fun selectServer(server: VpnServer) {
        repository.saveLastSelectedServerId(server.id)
        _uiState.update { it.copy(selectedServerId = server.id) }
    }

    fun connectSelectedServer() {
        val server = _uiState.value.selectedServer ?: return
        connectToServer(server)
    }

    fun connectToServer(server: VpnServer) {
        selectServer(server)
        val candidates = buildFailoverCandidates(server)
        TvOpenVpnService.startConnect(
            context = getApplication(),
            serverId = server.id,
            serverName = server.hostName,
            countryShort = server.countryShort,
            ovpnBase64 = server.ovpnBase64,
            failoverCandidates = candidates,
        )
    }

    private fun buildFailoverCandidates(primary: VpnServer): List<VpnConnectCandidate> {
        val state = _uiState.value
        val sameCountry = state.servers.filter {
            it.id != primary.id &&
                it.countryShort.equals(primary.countryShort, ignoreCase = true) &&
                !it.isMeasuredUnreachable
        }
        val rankedBackups = sameCountry
            .sortedWith(
                compareBy<VpnServer> { VpnFailoverQueue.isRecentlyFailed(it.id) }
                    .thenByDescending { it.protocolLabel.equals("TCP", ignoreCase = true) }
                    .thenByDescending { it.measuredLatencyMs != null && it.measuredLatencyMs > 0 }
                    .thenBy { it.effectivePingMs }
                    .thenByDescending { it.score }
            )
            .take(5)

        return (listOf(primary) + rankedBackups).map {
            VpnConnectCandidate(
                serverId = it.id,
                serverName = it.hostName,
                countryShort = it.countryShort,
                ovpnBase64 = it.ovpnBase64,
            )
        }
    }

    fun disconnect() {
        TvOpenVpnService.stop(getApplication())
    }

    fun setLogsDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(showLogsDialog = visible) }
    }

    private fun buildCountryOptions(servers: List<VpnServer>): List<CountryFilterOption> {
        val grouped = servers.groupBy { it.countryShort }
        val sorted = grouped.entries
            .map { (code, items) ->
                CountryFilterOption(
                    code = code,
                    label = items.first().countryLong,
                    count = items.size,
                )
            }
            .sortedByDescending { it.count }
        return listOf(
            CountryFilterOption(
                code = MainUiState.ALL_COUNTRIES_CODE,
                label = "All",
                count = servers.size,
            )
        ) + sorted
    }

    private fun filterAndSort(
        servers: List<VpnServer>,
        countryCode: String,
        sortMode: ServerSortMode,
    ): List<VpnServer> {
        val filtered = if (countryCode == MainUiState.ALL_COUNTRIES_CODE) {
            servers
        } else {
            servers.filter { it.countryShort.equals(countryCode, ignoreCase = true) }
        }
        return when (sortMode) {
            ServerSortMode.LATENCY -> filtered.sortedWith(
                compareBy<VpnServer> { it.isMeasuredUnreachable }
                    .thenByDescending { it.measuredLatencyMs != null && it.measuredLatencyMs > 0 }
                    .thenBy { it.effectivePingMs }
                    .thenByDescending { it.score }
            )
            ServerSortMode.SPEED -> filtered.sortedByDescending { it.speedMbps }
            ServerSortMode.SCORE -> filtered.sortedByDescending { it.score }
        }
    }
}
