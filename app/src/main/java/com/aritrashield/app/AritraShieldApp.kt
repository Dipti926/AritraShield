package com.aritrashield.app

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.aritrashield.app.data.local.AritraShieldDatabase
import com.aritrashield.app.data.prefs.AritraShieldPreferences
import com.aritrashield.app.data.repository.NetworkEngineRepository
import com.aritrashield.app.data.repository.UnifiedNetworkEngineRepository
import com.aritrashield.app.engine.AppCrashLogger
import com.aritrashield.app.engine.DnsFilterEngine
import com.aritrashield.app.engine.DualLaneNetworkManager
import com.aritrashield.app.firewall.AppIconFetcher
import com.aritrashield.app.firewall.InstalledAppsRepository
import com.aritrashield.app.firewall.ShizukuFirewallManager

class AritraShieldApp : Application(), ImageLoaderFactory {

    lateinit var database: AritraShieldDatabase
        private set

    lateinit var preferences: AritraShieldPreferences
        private set

    lateinit var dualLaneNetworkManager: DualLaneNetworkManager
        private set

    lateinit var dnsFilterEngine: DnsFilterEngine
        private set

    lateinit var engineRepository: NetworkEngineRepository
        private set

    lateinit var shizukuFirewallManager: ShizukuFirewallManager
        private set

    lateinit var installedAppsRepository: InstalledAppsRepository
        private set

    override fun onCreate() {
        super.onCreate()
        AppCrashLogger.init(this)
        database = AritraShieldDatabase.getInstance(this)
        preferences = AritraShieldPreferences(this)
        dualLaneNetworkManager = DualLaneNetworkManager(this)
        dnsFilterEngine = DnsFilterEngine(this, database.blocklistDao(), database.dnsLogDao())
        engineRepository = UnifiedNetworkEngineRepository(
            context = this,
            database = database,
            preferences = preferences,
            dualLaneManager = dualLaneNetworkManager,
            dnsFilterEngine = dnsFilterEngine
        )
        shizukuFirewallManager = ShizukuFirewallManager(this, database.appRuleDao())
        installedAppsRepository = InstalledAppsRepository(this, database.appRuleDao())
        // Here and not in the Activity: the VPN service relies on Shizuku state too.
        shizukuFirewallManager.registerListeners()
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(AppIconFetcher.Factory(packageManager))
            }
            .crossfade(true)
            .build()
    }
}
