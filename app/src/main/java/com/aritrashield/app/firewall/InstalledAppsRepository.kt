package com.aritrashield.app.firewall

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.aritrashield.app.data.local.AppRuleDao
import com.aritrashield.app.data.local.AppRuleEntity
import com.aritrashield.app.data.model.FirewallAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Loads installed packages with INTERNET permission (or all launchable apps)
 * and merges them with persisted Room firewall rules.
 */
class InstalledAppsRepository(
    private val context: Context,
    private val appRuleDao: AppRuleDao
) {
    suspend fun loadApps(): List<FirewallAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val existingRules = appRuleDao.getAllRules().associateBy { it.packageName }

        val packages = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName != context.packageName }

        val result = packages.mapNotNull { appInfo ->
            val pkg = appInfo.packageName
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                .getOrDefault(pkg)
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            val saved = existingRules[pkg]

            FirewallAppInfo(
                packageName = pkg,
                uid = appInfo.uid,
                appName = label,
                isSystemApp = isSystem,
                wifiAllowed = saved?.wifiAllowed ?: true,
                mobileAllowed = saved?.mobileAllowed ?: true,
                backgroundBlocked = saved?.backgroundBlocked ?: false
            )
        }.sortedWith(compareBy({ it.isSystemApp }, { it.appName.lowercase() }))

        // Keep Room table seeded for instant rule counts on Dashboard
        if (existingRules.isEmpty() && result.isNotEmpty()) {
            appRuleDao.upsertRules(
                result.map {
                    AppRuleEntity(
                        packageName = it.packageName,
                        uid = it.uid,
                        appName = it.appName,
                        isSystemApp = it.isSystemApp,
                        wifiAllowed = it.wifiAllowed,
                        mobileAllowed = it.mobileAllowed,
                        backgroundBlocked = it.backgroundBlocked
                    )
                }
            )
        }

        result
    }
}
