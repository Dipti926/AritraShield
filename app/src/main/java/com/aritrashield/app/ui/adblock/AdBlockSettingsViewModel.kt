package com.aritrashield.app.ui.adblock

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.aritrashield.app.data.local.BlocklistDao
import com.aritrashield.app.data.local.BlocklistEntity
import com.aritrashield.app.data.model.ThemeMode
import com.aritrashield.app.data.prefs.AritraShieldPreferences
import com.aritrashield.app.data.repository.NetworkEngineRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AdBlockSettingsViewModel(
    private val engineRepository: NetworkEngineRepository,
    private val blocklistDao: BlocklistDao,
    private val preferences: AritraShieldPreferences
) : ViewModel() {

    val blocklists: StateFlow<List<BlocklistEntity>> = blocklistDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val themeMode: StateFlow<ThemeMode> = preferences.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThemeMode.SYSTEM)

    val dynamicColor: StateFlow<Boolean> = preferences.dynamicColor
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val privateDnsEnabled: StateFlow<Boolean> = preferences.privateDnsEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val privateDnsHost: StateFlow<String> = preferences.privateDnsHost
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "dns.adguard-dns.com")

    val showSpeedInStatusBar: StateFlow<Boolean> = preferences.showSpeedInStatusBar
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val showLiveNotification: StateFlow<Boolean> = preferences.showLiveNotification
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val blockQuic: StateFlow<Boolean> = preferences.blockQuic
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val bypassedPackages: StateFlow<Set<String>> = preferences.bypassedPackages
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun toggleAdBlock(enabled: Boolean) {
        viewModelScope.launch {
            engineRepository.setAdBlockEnabled(enabled)
        }
    }

    fun setShowSpeedInStatusBar(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setShowSpeedInStatusBar(enabled)
        }
    }

    fun setShowLiveNotification(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setShowLiveNotification(enabled)
        }
    }

    fun setBlockQuic(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setBlockQuic(enabled)
            runCatching { netmerge.Netmerge.setBlockQUIC(enabled) }
        }
    }

    fun toggleBypassedPackage(pkg: String, bypassed: Boolean) {
        viewModelScope.launch {
            preferences.toggleBypassedPackage(pkg, bypassed)
        }
    }

    fun setPrivateDnsConfig(enabled: Boolean, host: String) {
        viewModelScope.launch {
            preferences.setPrivateDnsConfig(enabled, host)
        }
    }

    fun syncBlocklists() {
        viewModelScope.launch {
            if (engineRepository is com.aritrashield.app.data.repository.UnifiedNetworkEngineRepository) {
                engineRepository.syncBlocklists()
            }
        }
    }

    fun setDomainBlocked(domain: String, blocked: Boolean) {
        viewModelScope.launch {
            engineRepository.setDomainBlocked(domain, blocked)
        }
    }

    fun clearLogs() {
        viewModelScope.launch {
            engineRepository.clearDnsLogs()
        }
    }

    fun toggleBlocklist(entity: BlocklistEntity, enabled: Boolean) {
        viewModelScope.launch {
            blocklistDao.setEnabled(entity.id, enabled)
            if (engineRepository is com.aritrashield.app.data.repository.UnifiedNetworkEngineRepository) {
                if (enabled) engineRepository.syncBlocklists()
                engineRepository.reloadBlocklists()
            }
        }
    }

    fun addCustomBlocklist(name: String, url: String) {
        viewModelScope.launch {
            blocklistDao.insert(
                BlocklistEntity(
                    name = name.trim(),
                    url = url.trim(),
                    description = "Custom filter list",
                    domainCount = 0,
                    isEnabled = true,
                    isCustom = true
                )
            )
            if (engineRepository is com.aritrashield.app.data.repository.UnifiedNetworkEngineRepository) {
                engineRepository.syncBlocklists()
            }
        }
    }

    fun deleteBlocklist(entity: BlocklistEntity) {
        viewModelScope.launch {
            if (engineRepository is com.aritrashield.app.data.repository.UnifiedNetworkEngineRepository) {
                engineRepository.deleteBlocklist(entity)
            }
        }
    }

    /** [open] runs off the main thread; [onDone] gets the number of domains, or -1 on failure. */
    fun importHostsFile(name: String, open: () -> java.io.InputStream?, onDone: (Int) -> Unit) {
        viewModelScope.launch {
            val repository = engineRepository as? com.aritrashield.app.data.repository.UnifiedNetworkEngineRepository
            val count = runCatching {
                val input = withContext(Dispatchers.IO) { open() } ?: error("Unreadable file")
                repository?.importHostsFile(name, input) ?: -1
            }.getOrDefault(-1)
            onDone(count)
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferences.setThemeMode(mode)
        }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setDynamicColor(enabled)
        }
    }

    class Factory(
        private val engineRepository: NetworkEngineRepository,
        private val blocklistDao: BlocklistDao,
        private val preferences: AritraShieldPreferences
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AdBlockSettingsViewModel(engineRepository, blocklistDao, preferences) as T
        }
    }
}
