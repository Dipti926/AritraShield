package com.aritrashield.app.network

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Persists and resolves per-app split-tunneling and interface-pinning policies
 * ([AppRoutingPolicy.COMBINED], [AppRoutingPolicy.WIFI_ONLY],
 * [AppRoutingPolicy.CELLULAR_ONLY], [AppRoutingPolicy.BYPASS]).
 */
class AppRoutingRepository(context: Context) {

    companion object {
        private const val PREFS_NAME = "dual_network_app_routing"
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val packageManager = appContext.packageManager

    // Fast in-memory caches queried on the packet-forwarding hot path.
    private val policyByPackage = ConcurrentHashMap<String, AppRoutingPolicy>()
    private val uidToPackages = ConcurrentHashMap<Int, List<String>>()

    private val _policies = MutableStateFlow<Map<String, AppRoutingPolicy>>(emptyMap())
    val policies: StateFlow<Map<String, AppRoutingPolicy>> = _policies.asStateFlow()

    init {
        loadSavedPolicies()
    }

    private fun loadSavedPolicies() {
        val loaded = mutableMapOf<String, AppRoutingPolicy>()
        for ((pkg, rawValue) in prefs.all) {
            val policyName = rawValue as? String ?: continue
            val policy = runCatching { AppRoutingPolicy.valueOf(policyName) }.getOrNull() ?: continue
            if (policy != AppRoutingPolicy.COMBINED) {
                loaded[pkg] = policy
                policyByPackage[pkg] = policy
            }
        }
        _policies.value = loaded
    }

    fun setPolicy(packageName: String, policy: AppRoutingPolicy) {
        if (policy == AppRoutingPolicy.COMBINED) {
            policyByPackage.remove(packageName)
            prefs.edit().remove(packageName).apply()
        } else {
            policyByPackage[packageName] = policy
            prefs.edit().putString(packageName, policy.name).apply()
        }
        _policies.value = HashMap(policyByPackage)
    }

    fun getPolicyForPackage(packageName: String): AppRoutingPolicy =
        policyByPackage[packageName] ?: AppRoutingPolicy.COMBINED

    fun getBypassedPackages(): Set<String> =
        policyByPackage.filterValues { it == AppRoutingPolicy.BYPASS }.keys.toSet()

    fun getPolicyForUid(uid: Int): AppRoutingPolicy {
        if (uid < 0) return AppRoutingPolicy.COMBINED
        val packages = uidToPackages.getOrPut(uid) {
            runCatching { packageManager.getPackagesForUid(uid)?.toList().orEmpty() }
                .getOrDefault(emptyList())
        }
        for (pkg in packages) {
            val policy = policyByPackage[pkg]
            if (policy != null && policy != AppRoutingPolicy.COMBINED) {
                return policy
            }
        }
        return AppRoutingPolicy.COMBINED
    }

    suspend fun loadInstalledUserApps(): List<InstalledAppRoutingItem> = withContext(Dispatchers.IO) {
        val selfPackage = appContext.packageName
        val currentPolicies = policyByPackage.toMap()
        val apps = runCatching {
            packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList())

        apps.asSequence()
            .filter { info ->
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystem = (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                info.packageName != selfPackage && (!isSystem || isUpdatedSystem)
            }
            .map { info ->
                val label = runCatching { packageManager.getApplicationLabel(info).toString() }
                    .getOrDefault(info.packageName)
                InstalledAppRoutingItem(
                    packageName = info.packageName,
                    appName = label,
                    uid = info.uid,
                    isSystemApp = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    policy = currentPolicies[info.packageName] ?: AppRoutingPolicy.COMBINED
                )
            }
            .sortedBy { it.appName.lowercase() }
            .toList()
    }
}
