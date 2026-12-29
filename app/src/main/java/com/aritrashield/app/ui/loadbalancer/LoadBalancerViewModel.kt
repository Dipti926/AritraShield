package com.aritrashield.app.ui.loadbalancer

import android.app.Application
import android.net.VpnService
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aritrashield.app.network.AppRoutingPolicy
import com.aritrashield.app.network.DualNetworkState
import com.aritrashield.app.network.DualSpeedTestRunner
import com.aritrashield.app.network.DualVpnService
import com.aritrashield.app.network.InstalledAppRoutingItem
import com.aritrashield.app.network.RoutingMode
import com.aritrashield.app.network.SpeedTestResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates the Dual-Network Load Balancer UI with [DualVpnService],
 * [DualNetworkManager], [DualSpeedTestRunner], and [AppRoutingRepository].
 */
class LoadBalancerViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val networkManager = DualVpnService.getOrCreateNetworkManager(appContext)
    private val appRoutingRepo = DualVpnService.getOrCreateAppRoutingRepository(appContext)
    private val preferences = com.aritrashield.app.data.prefs.AritraShieldPreferences(appContext)
    private val speedTestRunner = DualSpeedTestRunner(networkManager)

    val networkState: StateFlow<DualNetworkState> = networkManager.state
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = networkManager.state.value
        )

    private val _elapsedDurationMs = MutableStateFlow(0L)
    val elapsedDurationMs: StateFlow<Long> = _elapsedDurationMs.asStateFlow()

    private val _speedTestResult = MutableStateFlow(SpeedTestResult())
    val speedTestResult: StateFlow<SpeedTestResult> = _speedTestResult.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppRoutingItem>>(emptyList())
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _isLoadingApps = MutableStateFlow(false)
    val isLoadingApps: StateFlow<Boolean> = _isLoadingApps.asStateFlow()

    val filteredApps: StateFlow<List<InstalledAppRoutingItem>> = combine(
        _installedApps,
        appRoutingRepo.policies,
        _searchQuery
    ) { apps, policies, query ->
        val trimmed = query.trim().lowercase()
        apps.asSequence()
            .map { item ->
                item.copy(policy = policies[item.packageName] ?: AppRoutingPolicy.COMBINED)
            }
            .filter { item ->
                trimmed.isEmpty() ||
                    item.appName.lowercase().contains(trimmed) ||
                    item.packageName.lowercase().contains(trimmed)
            }
            .toList()
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    private var timerJob: Job? = null
    private var speedTestJob: Job? = null

    init {
        viewModelScope.launch {
            preferences.keepCellularStandbyScreenOff.collect { keep ->
                networkManager.setKeepCellularStandbyScreenOff(keep)
            }
        }
        viewModelScope.launch {
            preferences.boostProfile.collect { profile ->
                networkManager.setBoostProfile(profile)
            }
        }
        viewModelScope.launch {
            networkManager.state.collect { state ->
                if (state.isRunning && state.sessionStartTimeMs > 0L) {
                    startConnectionTimer(state.sessionStartTimeMs)
                } else {
                    timerJob?.cancel()
                    timerJob = null
                    _elapsedDurationMs.value = 0L
                }
            }
        }
        loadInstalledApps()
    }

    /**
     * Returns a non-null VPN consent [android.content.Intent] if the user must approve VPN access,
     * or starts/stops [DualVpnService] directly and returns `null`.
     */
    fun toggleConnection(): android.content.Intent? {
        val state = networkManager.state.value
        if (state.isRunning || state.isStarting) {
            DualVpnService.stop(appContext)
            return null
        }
        val consentIntent = VpnService.prepare(appContext)
        if (consentIntent != null) {
            return consentIntent
        }
        DualVpnService.start(appContext)
        return null
    }

    fun startAfterPermissionGranted() {
        DualVpnService.start(appContext)
    }

    fun selectRoutingMode(mode: RoutingMode) {
        networkManager.setRoutingMode(mode)
    }

    fun selectBoostProfile(profile: com.aritrashield.app.network.BoostProfile) {
        networkManager.setBoostProfile(profile)
        viewModelScope.launch {
            preferences.setBoostProfile(profile)
        }
    }

    fun updateWifiWeightPercent(percent: Int) {
        networkManager.setManualWifiWeight(percent.coerceIn(0, 100))
    }

    fun setKeepCellularStandbyScreenOff(enabled: Boolean) {
        networkManager.setKeepCellularStandbyScreenOff(enabled)
        viewModelScope.launch {
            preferences.setKeepCellularStandbyScreenOff(enabled)
        }
    }

    fun setUiVisible(visible: Boolean) {
        networkManager.setUiVisible(visible)
    }

    fun dismissCellularSleepWarning() {
        networkManager.dismissCellularSleepWarning()
    }

    fun runSpeedTest() {
        if (_speedTestResult.value.isRunning) return
        speedTestJob?.cancel()
        speedTestJob = viewModelScope.launch {
            speedTestRunner.runComparisonTest { progressResult ->
                _speedTestResult.value = progressResult
            }
        }
    }

    fun loadInstalledApps() {
        if (_isLoadingApps.value) return
        viewModelScope.launch {
            _isLoadingApps.value = true
            _installedApps.value = appRoutingRepo.loadInstalledUserApps()
            _isLoadingApps.value = false
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setAppPolicy(packageName: String, policy: AppRoutingPolicy) {
        appRoutingRepo.setPolicy(packageName, policy)
    }

    private fun startConnectionTimer(sessionStartMs: Long) {
        if (timerJob?.isActive == true) return
        timerJob = viewModelScope.launch {
            while (isActive) {
                _elapsedDurationMs.value = (System.currentTimeMillis() - sessionStartMs).coerceAtLeast(0L)
                delay(1_000L)
            }
        }
    }

    override fun onCleared() {
        timerJob?.cancel()
        speedTestJob?.cancel()
        super.onCleared()
    }
}
