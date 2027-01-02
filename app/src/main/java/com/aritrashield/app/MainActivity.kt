package com.aritrashield.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.aritrashield.app.data.model.EngineState
import com.aritrashield.app.data.model.ThemeMode
import com.aritrashield.app.ui.adblock.AdBlockSettingsViewModel
import com.aritrashield.app.ui.firewall.FirewallViewModel
import com.aritrashield.app.ui.navigation.AritraShieldRoot
import com.aritrashield.app.ui.theme.AritraShieldTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val app: AritraShieldApp
        get() = application as AritraShieldApp

    private val firewallViewModel: FirewallViewModel by viewModels {
        FirewallViewModel.Factory(
            installedAppsRepository = app.installedAppsRepository,
            shizukuManager = app.shizukuFirewallManager,
            appRuleDao = app.database.appRuleDao()
        )
    }

    private val adBlockViewModel: AdBlockSettingsViewModel by viewModels {
        AdBlockSettingsViewModel.Factory(
            engineRepository = app.engineRepository,
            blocklistDao = app.database.blocklistDao(),
            preferences = app.preferences
        )
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            lifecycleScope.launch { app.engineRepository.startEngine() }
        } else {
            com.aritrashield.app.engine.AppCrashLogger.recordEvent("INFO", "VPN", "VPN permission dialog dismissed")
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        launchVpnWithPermissionCheck()
    }

    private fun handleToggleEngine() {
        val state = app.engineRepository.engineState.value
        if (state == EngineState.RUNNING || state == EngineState.STARTING) {
            lifecycleScope.launch { app.engineRepository.stopEngine() }
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }.onFailure {
                com.aritrashield.app.engine.AppCrashLogger.recordException("MainActivity", "Notification permission request failed", it)
                launchVpnWithPermissionCheck()
            }
            return
        }

        launchVpnWithPermissionCheck()
    }

    private fun launchVpnWithPermissionCheck() {
        try {
            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                lifecycleScope.launch { app.engineRepository.startEngine() }
            }
        } catch (t: Throwable) {
            com.aritrashield.app.engine.AppCrashLogger.recordException("MainActivity", "Failed to prepare/start VPN", t)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val themeMode by app.preferences.themeMode.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            val dynamicColor by app.preferences.dynamicColor.collectAsStateWithLifecycle(initialValue = true)

            AritraShieldTheme(
                themeMode = themeMode,
                dynamicColor = dynamicColor
            ) {
                AritraShieldRoot(
                    engineRepository = app.engineRepository,
                    firewallViewModel = firewallViewModel,
                    adBlockViewModel = adBlockViewModel,
                    onToggleEngineRequest = ::handleToggleEngine
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.shizukuFirewallManager.refreshStatus()
    }

    // Live statistics are sampled only while the app is on screen.
    override fun onStart() {
        super.onStart()
        app.dualLaneNetworkManager.setUiVisible(true)
    }

    override fun onStop() {
        app.dualLaneNetworkManager.setUiVisible(false)
        super.onStop()
    }
}
