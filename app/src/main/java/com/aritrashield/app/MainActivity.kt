package com.aritrashield.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aritrashield.app.data.model.ThemeMode
import com.aritrashield.app.ui.adblock.AdBlockSettingsViewModel
import com.aritrashield.app.ui.firewall.FirewallViewModel
import com.aritrashield.app.ui.navigation.AritraShieldRoot
import com.aritrashield.app.ui.theme.AritraShieldTheme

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        app.shizukuFirewallManager.registerListeners()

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
                    adBlockViewModel = adBlockViewModel
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.shizukuFirewallManager.refreshStatus()
    }

    override fun onDestroy() {
        app.shizukuFirewallManager.unregisterListeners()
        super.onDestroy()
    }
}
