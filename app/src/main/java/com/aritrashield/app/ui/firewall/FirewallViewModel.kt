package com.aritrashield.app.ui.firewall

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.aritrashield.app.data.local.AppRuleDao
import com.aritrashield.app.data.model.FirewallAppInfo
import com.aritrashield.app.data.model.ShizukuStatus
import com.aritrashield.app.firewall.InstalledAppsRepository
import com.aritrashield.app.firewall.ShizukuDiagnostics
import com.aritrashield.app.firewall.ShizukuFirewallManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AppFilterChip(val label: String) {
    ALL("All"),
    USER("User"),
    SYSTEM("System"),
    BLOCKED("Blocked"),
    ALLOWED("Allowed")
}

class FirewallViewModel(
    private val installedAppsRepository: InstalledAppsRepository,
    private val shizukuManager: ShizukuFirewallManager,
    private val appRuleDao: AppRuleDao
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedFilter = MutableStateFlow(AppFilterChip.ALL)
    val selectedFilter: StateFlow<AppFilterChip> = _selectedFilter.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _feedbackMessage = MutableStateFlow<String?>(null)
    val feedbackMessage: StateFlow<String?> = _feedbackMessage.asStateFlow()

    private val _installedApps = MutableStateFlow<List<FirewallAppInfo>>(emptyList())

    val shizukuStatus: StateFlow<ShizukuStatus> = shizukuManager.status
    val shizukuDiagnostics: StateFlow<ShizukuDiagnostics> = shizukuManager.diagnostics

    val blockedRulesCount: StateFlow<Int> = appRuleDao.observeBlockedRuleCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val filteredApps: StateFlow<List<FirewallAppInfo>> = combine(
        _installedApps,
        appRuleDao.observeAllRules(),
        _searchQuery,
        _selectedFilter
    ) { installed, rules, query, filter ->
        val rulesByPkg = rules.associateBy { it.packageName }
        val merged = installed.map { app ->
            val saved = rulesByPkg[app.packageName]
            if (saved != null) {
                app.copy(
                    wifiAllowed = saved.wifiAllowed,
                    mobileAllowed = saved.mobileAllowed,
                    backgroundBlocked = saved.backgroundBlocked
                )
            } else {
                app
            }
        }

        val normalizedQuery = query.trim().lowercase()
        merged.filter { app ->
            val matchesQuery = normalizedQuery.isEmpty() ||
                app.appName.lowercase().contains(normalizedQuery) ||
                app.packageName.lowercase().contains(normalizedQuery)

            val matchesFilter = when (filter) {
                AppFilterChip.ALL -> true
                AppFilterChip.USER -> !app.isSystemApp
                AppFilterChip.SYSTEM -> app.isSystemApp
                AppFilterChip.BLOCKED -> app.isAnyBlocked
                AppFilterChip.ALLOWED -> !app.isAnyBlocked
            }
            matchesQuery && matchesFilter
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        refreshApps()
    }

    fun refreshApps() {
        viewModelScope.launch {
            _isLoading.value = true
            _installedApps.value = installedAppsRepository.loadApps()
            _isLoading.value = false
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun selectFilter(filter: AppFilterChip) {
        _selectedFilter.value = filter
    }

    fun toggleWifi(app: FirewallAppInfo, allowed: Boolean) {
        viewModelScope.launch {
            val applied = shizukuManager.setWifiAllowed(app, allowed)
            if (!applied && shizukuStatus.value != ShizukuStatus.READY) {
                _feedbackMessage.value = "Saved ${app.appName} Wi-Fi rule locally (start Shizuku to enforce)"
            }
        }
    }

    fun toggleMobile(app: FirewallAppInfo, allowed: Boolean) {
        viewModelScope.launch {
            val applied = shizukuManager.setMobileAllowed(app, allowed)
            if (!applied && shizukuStatus.value != ShizukuStatus.READY) {
                _feedbackMessage.value = "Saved ${app.appName} mobile rule locally (start Shizuku to enforce)"
            }
        }
    }

    fun blockAllBackground() {
        viewModelScope.launch {
            val count = shizukuManager.blockAllUserBackground(_installedApps.value)
            _feedbackMessage.value = if (shizukuStatus.value == ShizukuStatus.READY) {
                "Restricted background data for $count user apps"
            } else {
                "Queued background restrictions in Room (start Shizuku to enforce)"
            }
        }
    }

    fun resetAllRules() {
        viewModelScope.launch {
            shizukuManager.resetAllRules(_installedApps.value)
            _feedbackMessage.value = "All firewall rules reset to Allowed"
        }
    }

    fun exportRules(onResult: (String) -> Unit) {
        viewModelScope.launch {
            val json = shizukuManager.exportRulesJson()
            onResult(json)
            _feedbackMessage.value = "Firewall rules exported as JSON"
        }
    }

    fun importRules(json: String) {
        viewModelScope.launch {
            runCatching {
                val count = shizukuManager.importRulesJson(json)
                _feedbackMessage.value = "Imported $count rules"
            }.onFailure {
                _feedbackMessage.value = "Invalid JSON: ${it.message}"
            }
        }
    }

    fun handleShizukuAction() {
        when (shizukuManager.refreshStatus()) {
            ShizukuStatus.PERMISSION_REQUIRED -> shizukuManager.requestPermission()
            ShizukuStatus.READY -> _feedbackMessage.value = "Shizuku is connected and ready"
            ShizukuStatus.NOT_RUNNING -> _feedbackMessage.value = "Please start Shizuku service first"
            ShizukuStatus.NOT_INSTALLED -> _feedbackMessage.value = "Please install Shizuku from Play Store / GitHub"
        }
    }

    fun clearFeedback() {
        _feedbackMessage.value = null
    }

    class Factory(
        private val installedAppsRepository: InstalledAppsRepository,
        private val shizukuManager: ShizukuFirewallManager,
        private val appRuleDao: AppRuleDao
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return FirewallViewModel(installedAppsRepository, shizukuManager, appRuleDao) as T
        }
    }
}
