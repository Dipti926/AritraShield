package com.aritrashield.app.ui.navigation

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.aritrashield.app.data.repository.NetworkEngineRepository
import com.aritrashield.app.ui.adblock.AdBlockSettingsScreen
import com.aritrashield.app.ui.adblock.AdBlockSettingsViewModel
import com.aritrashield.app.ui.booster.SpeedBoosterScreen
import com.aritrashield.app.ui.dashboard.DashboardScreen
import com.aritrashield.app.ui.firewall.FirewallScreen
import com.aritrashield.app.ui.firewall.FirewallViewModel
import com.aritrashield.app.ui.loadbalancer.AppRoutingScreen
import com.aritrashield.app.ui.loadbalancer.LoadBalancerDashboardScreen
import com.aritrashield.app.ui.loadbalancer.LoadBalancerViewModel
import kotlinx.coroutines.launch

enum class AritraShieldDestination(
    val route: String,
    val label: String,
    val icon: ImageVector
) {
    DASHBOARD("dashboard", "Home", Icons.Rounded.Home),
    BALANCER("load_balancer", "Balancer", Icons.Rounded.SwapHoriz),
    FIREWALL("firewall", "Firewall", Icons.Rounded.Shield),
    BOOSTER("booster", "Booster", Icons.Rounded.Speed),
    ADBLOCK("adblock", "AdBlock", Icons.Rounded.Block)
}

private const val ROUTE_APP_ROUTING = "load_balancer_app_routing"

@Composable
fun AritraShieldRoot(
    engineRepository: NetworkEngineRepository,
    firewallViewModel: FirewallViewModel,
    adBlockViewModel: AdBlockSettingsViewModel,
    onToggleEngineRequest: () -> Unit
) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val engineState by engineRepository.engineState.collectAsStateWithLifecycle()
    val speedMetrics by engineRepository.speedMetrics.collectAsStateWithLifecycle()
    val dualLaneStats by engineRepository.dualLaneStats.collectAsStateWithLifecycle()
    val adBlockStats by engineRepository.adBlockStats.collectAsStateWithLifecycle()
    val dnsLogs by engineRepository.dnsLogs.collectAsStateWithLifecycle()

    val firewallApps by firewallViewModel.filteredApps.collectAsStateWithLifecycle()
    val isLoadingApps by firewallViewModel.isLoading.collectAsStateWithLifecycle()
    val searchQuery by firewallViewModel.searchQuery.collectAsStateWithLifecycle()
    val selectedFilter by firewallViewModel.selectedFilter.collectAsStateWithLifecycle()
    val shizukuStatus by firewallViewModel.shizukuStatus.collectAsStateWithLifecycle()
    val shizukuDiagnostics by firewallViewModel.shizukuDiagnostics.collectAsStateWithLifecycle()
    val blockedRulesCount by firewallViewModel.blockedRulesCount.collectAsStateWithLifecycle()
    val feedbackMessage by firewallViewModel.feedbackMessage.collectAsStateWithLifecycle()

    val blocklists by adBlockViewModel.blocklists.collectAsStateWithLifecycle()
    val themeMode by adBlockViewModel.themeMode.collectAsStateWithLifecycle()
    val dynamicColor by adBlockViewModel.dynamicColor.collectAsStateWithLifecycle()
    val privateDnsEnabled by adBlockViewModel.privateDnsEnabled.collectAsStateWithLifecycle()
    val privateDnsHost by adBlockViewModel.privateDnsHost.collectAsStateWithLifecycle()
    val showSpeedInStatusBar by adBlockViewModel.showSpeedInStatusBar.collectAsStateWithLifecycle()
    val showLiveNotification by adBlockViewModel.showLiveNotification.collectAsStateWithLifecycle()
    val blockQuic by adBlockViewModel.blockQuic.collectAsStateWithLifecycle()
    val bypassedPackages by adBlockViewModel.bypassedPackages.collectAsStateWithLifecycle()
    val bypassApps by firewallViewModel.allApps.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val appRef = remember(context) { context.applicationContext as com.aritrashield.app.AritraShieldApp }
    val diagLogs by appRef.dualLaneNetworkManager.diagLogs.collectAsStateWithLifecycle()
    val crashEvents by com.aritrashield.app.engine.AppCrashLogger.events.collectAsStateWithLifecycle()
    val lastCrashTrace by com.aritrashield.app.engine.AppCrashLogger.lastCrashTrace.collectAsStateWithLifecycle()
    val lastErrorMessage by com.aritrashield.app.engine.AritraShieldVpnService.lastErrorMessage.collectAsStateWithLifecycle()
    val combinedDiagLogs = remember(diagLogs, crashEvents) {
        (diagLogs + crashEvents)
            .sortedByDescending { it.timestamp }
            .take(80)
    }

    val loadBalancerViewModel: LoadBalancerViewModel = viewModel()
    val lbNetworkState by loadBalancerViewModel.networkState.collectAsStateWithLifecycle()
    val lbElapsedMs by loadBalancerViewModel.elapsedDurationMs.collectAsStateWithLifecycle()
    val lbSpeedTestResult by loadBalancerViewModel.speedTestResult.collectAsStateWithLifecycle()
    val lbApps by loadBalancerViewModel.filteredApps.collectAsStateWithLifecycle()
    val lbSearchQuery by loadBalancerViewModel.searchQuery.collectAsStateWithLifecycle()
    val lbIsLoadingApps by loadBalancerViewModel.isLoadingApps.collectAsStateWithLifecycle()

    val dualVpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            loadBalancerViewModel.startAfterPermissionGranted()
        }
    }

    LaunchedEffect(feedbackMessage) {
        feedbackMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            firewallViewModel.clearFeedback()
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    fun navigateTab(dest: AritraShieldDestination) {
        navController.navigate(dest.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                AritraShieldDestination.entries.forEach { dest ->
                    val selected = currentRoute == dest.route
                    NavigationBarItem(
                        selected = selected,
                        onClick = { navigateTab(dest) },
                        icon = { Icon(imageVector = dest.icon, contentDescription = dest.label) },
                        label = { Text(dest.label, style = MaterialTheme.typography.labelMedium) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = AritraShieldDestination.DASHBOARD.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(AritraShieldDestination.DASHBOARD.route) {
                DashboardScreen(
                    engineState = engineState,
                    speedMetrics = speedMetrics,
                    adBlockStats = adBlockStats,
                    blockedRulesCount = blockedRulesCount,
                    shizukuStatus = shizukuStatus,
                    onToggleEngine = onToggleEngineRequest,
                    onShizukuAction = { firewallViewModel.handleShizukuAction() },
                    onNavigateToFirewall = { navigateTab(AritraShieldDestination.FIREWALL) },
                    onNavigateToBooster = { navigateTab(AritraShieldDestination.BOOSTER) },
                    onNavigateToAdBlock = { navigateTab(AritraShieldDestination.ADBLOCK) },
                    errorMessage = lastErrorMessage
                )
            }
            composable(AritraShieldDestination.BALANCER.route) {
                LoadBalancerDashboardScreen(
                    state = lbNetworkState,
                    elapsedDurationMs = lbElapsedMs,
                    speedTestResult = lbSpeedTestResult,
                    onToggleConnection = {
                        val consentIntent = loadBalancerViewModel.toggleConnection()
                        if (consentIntent != null) {
                            dualVpnPermissionLauncher.launch(consentIntent)
                        }
                    },
                    onSelectRoutingMode = loadBalancerViewModel::selectRoutingMode,
                    onWifiWeightChanged = loadBalancerViewModel::updateWifiWeightPercent,
                    onRunSpeedTest = loadBalancerViewModel::runSpeedTest,
                    onOpenAppRouting = {
                        navController.navigate(ROUTE_APP_ROUTING) {
                            launchSingleTop = true
                        }
                    },
                    onDismissCellularWarning = loadBalancerViewModel::dismissCellularSleepWarning,
                    onToggleKeepCellularStandby = loadBalancerViewModel::setKeepCellularStandbyScreenOff,
                    onSelectBoostProfile = loadBalancerViewModel::selectBoostProfile,
                    onUiVisibilityChanged = loadBalancerViewModel::setUiVisible
                )
            }
            composable(ROUTE_APP_ROUTING) {
                AppRoutingScreen(
                    apps = lbApps,
                    isLoading = lbIsLoadingApps,
                    searchQuery = lbSearchQuery,
                    onSearchQueryChange = loadBalancerViewModel::updateSearchQuery,
                    onSetAppPolicy = loadBalancerViewModel::setAppPolicy,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(AritraShieldDestination.FIREWALL.route) {
                FirewallScreen(
                    apps = firewallApps,
                    isLoading = isLoadingApps,
                    searchQuery = searchQuery,
                    selectedFilter = selectedFilter,
                    shizukuStatus = shizukuStatus,
                    onSearchQueryChange = firewallViewModel::updateSearchQuery,
                    onSelectFilter = firewallViewModel::selectFilter,
                    onSetFirewallMode = firewallViewModel::setFirewallMode,
                    onBlockAllBackground = firewallViewModel::blockAllBackground,
                    onResetRules = firewallViewModel::resetAllRules,
                    onExportJson = firewallViewModel::exportRules,
                    onImportJson = firewallViewModel::importRules,
                    onShizukuAction = firewallViewModel::handleShizukuAction
                )
            }
            composable(AritraShieldDestination.BOOSTER.route) {
                SpeedBoosterScreen(
                    stats = dualLaneStats,
                    onToggleDualLane = { enabled ->
                        scope.launch { engineRepository.setDualLaneEnabled(enabled) }
                    },
                    onSelectMode = { mode ->
                        scope.launch { engineRepository.setDualLaneMode(mode) }
                    },
                    onRunSpeedTest = {
                        scope.launch { engineRepository.runSpeedTest() }
                    },
                    onSelectPowerProfile = { profile ->
                        scope.launch {
                            appRef.preferences.setPowerProfile(profile)
                            appRef.dualLaneNetworkManager.setPowerProfile(profile)
                        }
                    },
                    onToggleBoostNow = { active ->
                        appRef.dualLaneNetworkManager.setBoostNow(active)
                    },
                    onUiVisibilityChanged = { visible ->
                        appRef.dualLaneNetworkManager.setUiVisible(visible)
                    },
                    blockQuic = blockQuic,
                    onToggleBlockQuic = adBlockViewModel::setBlockQuic,
                    bypassedPackages = bypassedPackages,
                    availableApps = bypassApps,
                    onToggleBypassApp = adBlockViewModel::toggleBypassedPackage,
                    diagLogs = combinedDiagLogs,
                    onClearDiagLogs = { appRef.dualLaneNetworkManager.clearDiagLogs() },
                    lastCrashTrace = lastCrashTrace,
                    onClearCrashLog = { com.aritrashield.app.engine.AppCrashLogger.clearCrashLog() }
                )
            }
            composable(AritraShieldDestination.ADBLOCK.route) {
                AdBlockSettingsScreen(
                    adBlockStats = adBlockStats,
                    dnsLogs = dnsLogs,
                    blocklists = blocklists,
                    themeMode = themeMode,
                    dynamicColor = dynamicColor,
                    shizukuDiagnostics = shizukuDiagnostics,
                    onToggleAdBlock = adBlockViewModel::toggleAdBlock,
                    onSetDomainBlocked = adBlockViewModel::setDomainBlocked,
                    onClearLogs = adBlockViewModel::clearLogs,
                    onToggleBlocklist = adBlockViewModel::toggleBlocklist,
                    onAddCustomBlocklist = adBlockViewModel::addCustomBlocklist,
                    onDeleteBlocklist = adBlockViewModel::deleteBlocklist,
                    onSelectThemeMode = adBlockViewModel::setThemeMode,
                    onToggleDynamicColor = adBlockViewModel::setDynamicColor,
                    onRecheckShizuku = firewallViewModel::handleShizukuAction,
                    privateDnsEnabled = privateDnsEnabled,
                    privateDnsHost = privateDnsHost,
                    onApplyPrivateDns = { enabled, host ->
                        scope.launch {
                            val app = context.applicationContext as com.aritrashield.app.AritraShieldApp
                            val (ok, msg) = app.shizukuFirewallManager.setPrivateDnsAdBlock(enabled, host)
                            if (ok) {
                                adBlockViewModel.setPrivateDnsConfig(enabled, host)
                            }
                            snackbarHostState.showSnackbar(msg)
                        }
                    },
                    onSyncBlocklists = {
                        adBlockViewModel.syncBlocklists()
                        scope.launch {
                            snackbarHostState.showSnackbar("Syncing remote blocklists…")
                        }
                    },
                    showSpeedInStatusBar = showSpeedInStatusBar,
                    showLiveNotification = showLiveNotification,
                    onToggleSpeedInStatusBar = adBlockViewModel::setShowSpeedInStatusBar,
                    onToggleLiveNotification = adBlockViewModel::setShowLiveNotification
                )
            }
        }
    }
}
