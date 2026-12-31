package com.aritrashield.app.firewall

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.aritrashield.app.data.local.AppRuleDao
import com.aritrashield.app.data.local.AppRuleEntity
import com.aritrashield.app.data.model.FirewallAppInfo
import com.aritrashield.app.data.model.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method

data class ShizukuDiagnostics(
    val status: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val shizukuVersion: String = "—",
    val uid: Int = -1,
    val seLinuxContext: String = "Unknown",
    val lastCommand: String = "None",
    val lastResult: String = "Idle"
)

class ShizukuFirewallManager(
    private val context: Context,
    private val appRuleDao: AppRuleDao
) {
    companion object {
        private const val TAG = "ShizukuFirewallManager"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val REQUEST_CODE_SHIZUKU = 1001

        private val DNS_HOSTNAME_REGEX = Regex(
            "^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$"
        )
        private val PACKAGE_NAME_REGEX = Regex(
            "^[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+$"
        )
        private val ALLOWED_FIREWALL_MODES = setOf("ALLOW", "SOFT_ALLOW", "BLOCK")

        internal fun isValidPrivateDnsHostname(hostname: String): Boolean =
            DNS_HOSTNAME_REGEX.matches(hostname)

        internal fun isValidPackageName(packageName: String): Boolean =
            PACKAGE_NAME_REGEX.matches(packageName)

        internal fun isValidUid(uid: Int): Boolean = uid >= 0
    }

    private val _status = MutableStateFlow(ShizukuStatus.NOT_RUNNING)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val _diagnostics = MutableStateFlow(ShizukuDiagnostics())
    val diagnostics: StateFlow<ShizukuDiagnostics> = _diagnostics.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val newProcessMethod: Method? by lazy {
        runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
        }.onFailure {
            Log.w(TAG, "Unable to reflect Shizuku.newProcess", it)
        }.getOrNull()
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        _status.value = ShizukuStatus.NOT_RUNNING
        _diagnostics.value = _diagnostics.value.copy(
            status = ShizukuStatus.NOT_RUNNING,
            lastResult = "Shizuku binder disconnected"
        )
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                refreshStatus()
            } else {
                _status.value = ShizukuStatus.PERMISSION_REQUIRED
                _lastError.value = "Shizuku permission denied"
            }
        }
    }

    fun registerListeners() {
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.addRequestPermissionResultListener(permissionResultListener) }
        refreshStatus()
    }

    fun unregisterListeners() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    fun refreshStatus(): ShizukuStatus {
        val installed = isShizukuInstalled()
        if (!installed) {
            _status.value = ShizukuStatus.NOT_INSTALLED
            _diagnostics.value = ShizukuDiagnostics(
                status = ShizukuStatus.NOT_INSTALLED,
                lastResult = "Shizuku app not installed"
            )
            return ShizukuStatus.NOT_INSTALLED
        }

        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            _status.value = ShizukuStatus.NOT_RUNNING
            _diagnostics.value = ShizukuDiagnostics(
                status = ShizukuStatus.NOT_RUNNING,
                lastResult = "Shizuku service is not running"
            )
            return ShizukuStatus.NOT_RUNNING
        }

        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!granted) {
            _status.value = ShizukuStatus.PERMISSION_REQUIRED
            _diagnostics.value = ShizukuDiagnostics(
                status = ShizukuStatus.PERMISSION_REQUIRED,
                shizukuVersion = runCatching { Shizuku.getVersion().toString() }.getOrDefault("—"),
                lastResult = "Awaiting Shizuku permission grant"
            )
            return ShizukuStatus.PERMISSION_REQUIRED
        }

        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val version = runCatching { Shizuku.getVersion().toString() }.getOrDefault("—")
        val selinux = runCatching { Shizuku.getSELinuxContext() ?: "Unknown" }.getOrDefault("Unknown")

        _status.value = ShizukuStatus.READY
        _diagnostics.value = _diagnostics.value.copy(
            status = ShizukuStatus.READY,
            shizukuVersion = version,
            uid = uid,
            seLinuxContext = selinux,
            lastResult = "Connected (UID $uid)"
        )
        return ShizukuStatus.READY
    }

    fun requestPermission() {
        runCatching {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11()) {
                Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            }
        }.onFailure {
            _lastError.value = "Failed to request Shizuku permission: ${it.message}"
        }
    }

    fun isShizukuInstalled(): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    fun clearError() {
        _lastError.value = null
    }

    /**
     * Enables or disables Android system-wide Private DNS (DNS-over-TLS) adblocking via Shizuku.
     * Works alongside the VPN's native UDP:53 filter so bypassed apps and non-VPN periods stay protected.
     */
    suspend fun setPrivateDnsAdBlock(
        enabled: Boolean,
        hostname: String = "dns.adguard-dns.com"
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (_status.value != ShizukuStatus.READY) {
            return@withContext false to "Start Shizuku to configure system Private DNS"
        }
        val cleanHost = hostname.trim().lowercase().removePrefix("https://").removePrefix("http://").substringBefore("/")
        val cmd = if (enabled) {
            if (!isValidPrivateDnsHostname(cleanHost)) {
                return@withContext false to "Enter a valid Private DNS hostname (letters, digits, dots, and hyphens only)"
            }
            "settings put global private_dns_mode hostname && settings put global private_dns_specifier $cleanHost"
        } else {
            "settings put global private_dns_mode opportunistic"
        }
        val (ok, out) = execShell(cmd)
        _diagnostics.value = _diagnostics.value.copy(
            lastCommand = if (enabled) "Private DNS -> $cleanHost" else "Private DNS -> Automatic",
            lastResult = if (ok) "OK" else out.ifBlank { "Command failed" }
        )
        ok to if (ok) {
            if (enabled) "System Private DNS set to $cleanHost" else "System Private DNS restored to Automatic"
        } else {
            out.ifBlank { "Unable to update Private DNS via Shizuku" }
        }
    }

    suspend fun getPrivateDnsStatus(): String = withContext(Dispatchers.IO) {
        if (_status.value != ShizukuStatus.READY) return@withContext "Shizuku offline"
        val (okMode, mode) = execShell("settings get global private_dns_mode")
        val (_, host) = execShell("settings get global private_dns_specifier")
        if (!okMode) return@withContext "Unknown"
        when (mode.trim()) {
            "hostname" -> "Active: ${host.trim().ifBlank { "custom" }}"
            "off" -> "Off"
            else -> "Automatic"
        }
    }

    /**
     * Applies NetCordon-style 3-state per-app firewall policy:
     * - [com.aritrashield.app.data.model.AppFirewallMode.ALLOW]: Full foreground + background access.
     * - [com.aritrashield.app.data.model.AppFirewallMode.SOFT_ALLOW]: Foreground only (background blocked).
     * - [com.aritrashield.app.data.model.AppFirewallMode.BLOCK]: Full network blackout.
     */
    suspend fun setAppFirewallMode(
        app: FirewallAppInfo,
        mode: com.aritrashield.app.data.model.AppFirewallMode
    ): Boolean = withContext(Dispatchers.IO) {
        val wifiAllowed = mode != com.aritrashield.app.data.model.AppFirewallMode.BLOCK
        val mobileAllowed = mode != com.aritrashield.app.data.model.AppFirewallMode.BLOCK
        val bgBlocked = mode != com.aritrashield.app.data.model.AppFirewallMode.ALLOW

        appRuleDao.upsertRule(
            AppRuleEntity(
                packageName = app.packageName,
                uid = app.uid,
                appName = app.appName,
                isSystemApp = app.isSystemApp,
                wifiAllowed = wifiAllowed,
                mobileAllowed = mobileAllowed,
                backgroundBlocked = bgBlocked,
                firewallMode = mode.name
            )
        )
        applyIsolationMode(app.uid, app.packageName, mode)
    }

    /**
     * Toggles Wi-Fi access for a given app and persists the state in Room.
     */
    suspend fun setWifiAllowed(app: FirewallAppInfo, allowed: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val mode = when {
                !allowed && !app.mobileAllowed -> com.aritrashield.app.data.model.AppFirewallMode.BLOCK
                !allowed || app.backgroundBlocked -> com.aritrashield.app.data.model.AppFirewallMode.SOFT_ALLOW
                else -> com.aritrashield.app.data.model.AppFirewallMode.ALLOW
            }
            appRuleDao.upsertRule(
                AppRuleEntity(
                    packageName = app.packageName,
                    uid = app.uid,
                    appName = app.appName,
                    isSystemApp = app.isSystemApp,
                    wifiAllowed = allowed,
                    mobileAllowed = app.mobileAllowed,
                    backgroundBlocked = app.backgroundBlocked,
                    firewallMode = mode.name
                )
            )
            applyUidPolicy(
                uid = app.uid,
                packageName = app.packageName,
                wifiAllowed = allowed,
                mobileAllowed = app.mobileAllowed,
                backgroundBlocked = app.backgroundBlocked
            )
        }

    /**
     * Toggles Mobile Data access for a given app and persists the state in Room.
     */
    suspend fun setMobileAllowed(app: FirewallAppInfo, allowed: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val mode = when {
                !app.wifiAllowed && !allowed -> com.aritrashield.app.data.model.AppFirewallMode.BLOCK
                !allowed || app.backgroundBlocked -> com.aritrashield.app.data.model.AppFirewallMode.SOFT_ALLOW
                else -> com.aritrashield.app.data.model.AppFirewallMode.ALLOW
            }
            appRuleDao.upsertRule(
                AppRuleEntity(
                    packageName = app.packageName,
                    uid = app.uid,
                    appName = app.appName,
                    isSystemApp = app.isSystemApp,
                    wifiAllowed = app.wifiAllowed,
                    mobileAllowed = allowed,
                    backgroundBlocked = app.backgroundBlocked,
                    firewallMode = mode.name
                )
            )
            applyUidPolicy(
                uid = app.uid,
                packageName = app.packageName,
                wifiAllowed = app.wifiAllowed,
                mobileAllowed = allowed,
                backgroundBlocked = app.backgroundBlocked
            )
        }

    suspend fun blockAllUserBackground(apps: List<FirewallAppInfo>): Int =
        withContext(Dispatchers.IO) {
            var applied = 0
            apps.filter { !it.isSystemApp }.forEach { app ->
                appRuleDao.upsertRule(
                    AppRuleEntity(
                        packageName = app.packageName,
                        uid = app.uid,
                        appName = app.appName,
                        isSystemApp = false,
                        wifiAllowed = true,
                        mobileAllowed = true,
                        backgroundBlocked = true,
                        firewallMode = com.aritrashield.app.data.model.AppFirewallMode.SOFT_ALLOW.name
                    )
                )
                if (_status.value == ShizukuStatus.READY) {
                    val ok = applyIsolationMode(
                        app.uid,
                        app.packageName,
                        com.aritrashield.app.data.model.AppFirewallMode.SOFT_ALLOW
                    )
                    if (ok) applied++
                }
            }
            applied
        }

    suspend fun resetAllRules(apps: List<FirewallAppInfo>): Boolean =
        withContext(Dispatchers.IO) {
            appRuleDao.resetAllRules()
            if (_status.value != ShizukuStatus.READY) return@withContext true

            var allOk = true
            apps.forEach { app ->
                val ok = applyIsolationMode(
                    app.uid,
                    app.packageName,
                    com.aritrashield.app.data.model.AppFirewallMode.ALLOW
                )
                if (!ok) allOk = false
            }
            allOk
        }

    /**
     * Executes NetCordon-inspired Shizuku commands for [mode].
     */
    private fun applyIsolationMode(
        uid: Int,
        packageName: String,
        mode: com.aritrashield.app.data.model.AppFirewallMode
    ): Boolean {
        if (!isValidPackageName(packageName) || !isValidUid(uid)) {
            Log.w(TAG, "Rejected invalid firewall target: package='$packageName', uid=$uid")
            _diagnostics.value = _diagnostics.value.copy(
                lastCommand = "Rejected invalid target",
                lastResult = "Invalid package name or UID"
            )
            return false
        }
        if (_status.value != ShizukuStatus.READY) {
            _diagnostics.value = _diagnostics.value.copy(
                lastCommand = "Saved locally ($packageName -> ${mode.label})",
                lastResult = "Rule queued — start Shizuku to enforce"
            )
            return false
        }

        val cmds = mutableListOf<String>()
        val isRoot = _diagnostics.value.uid == 0

        when (mode) {
            com.aritrashield.app.data.model.AppFirewallMode.ALLOW -> {
                cmds.add("cmd connectivity set-package-networking-enabled true $packageName")
                cmds.add("cmd netpolicy remove restrict-background-blacklist $uid")
                cmds.add("cmd appops set $packageName RUN_IN_BACKGROUND allow")
                cmds.add("cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow")
                cmds.add("cmd appops set $packageName WAKE_LOCK allow")
                cmds.add("am set-standby-bucket $packageName active")
                if (isRoot) {
                    cmds.add("iptables -D OUTPUT -m owner --uid-owner $uid -j DROP 2>/dev/null || true")
                    cmds.add("ip6tables -D OUTPUT -m owner --uid-owner $uid -j DROP 2>/dev/null || true")
                }
            }
            com.aritrashield.app.data.model.AppFirewallMode.SOFT_ALLOW -> {
                // NetCordon SMART_SHIELD: allow foreground, restrict all background networking & wakelocks
                cmds.add("cmd connectivity set-package-networking-enabled true $packageName")
                cmds.add("cmd netpolicy add restrict-background-blacklist $uid")
                cmds.add("cmd appops set $packageName RUN_IN_BACKGROUND ignore")
                cmds.add("cmd appops set $packageName RUN_ANY_IN_BACKGROUND ignore")
                cmds.add("cmd appops set $packageName WAKE_LOCK ignore")
                cmds.add("am set-standby-bucket $packageName restricted")
                cmds.add("cmd deviceidle whitelist -$packageName")
                if (isRoot) {
                    cmds.add("iptables -D OUTPUT -m owner --uid-owner $uid -j DROP 2>/dev/null || true")
                    cmds.add("ip6tables -D OUTPUT -m owner --uid-owner $uid -j DROP 2>/dev/null || true")
                }
            }
            com.aritrashield.app.data.model.AppFirewallMode.BLOCK -> {
                // NetCordon TOTAL_BLACKOUT: full connectivity isolation
                cmds.add("cmd connectivity set-chain3-enabled true")
                cmds.add("cmd connectivity set-package-networking-enabled false $packageName")
                cmds.add("cmd netpolicy add restrict-background-blacklist $uid")
                cmds.add("cmd appops set $packageName RUN_IN_BACKGROUND ignore")
                cmds.add("cmd appops set $packageName RUN_ANY_IN_BACKGROUND ignore")
                cmds.add("cmd appops set $packageName WAKE_LOCK ignore")
                cmds.add("am set-standby-bucket $packageName restricted")
                cmds.add("cmd deviceidle whitelist -$packageName")
                if (isRoot) {
                    cmds.add("iptables -D OUTPUT -m owner --uid-owner $uid -j DROP 2>/dev/null; iptables -I OUTPUT -m owner --uid-owner $uid -j DROP 2>/dev/null")
                    cmds.add("ip6tables -D OUTPUT -m owner --uid-owner $uid -j DROP 2>/dev/null; ip6tables -I OUTPUT -m owner --uid-owner $uid -j DROP 2>/dev/null")
                }
            }
        }

        val combined = cmds.joinToString("; ")
        val (success, output) = execShell(combined)
        _diagnostics.value = _diagnostics.value.copy(
            lastCommand = "$packageName -> ${mode.label}",
            lastResult = if (success) "OK" else output.ifBlank { "Applied with warnings" }
        )
        return success
    }

    /**
     * Applies per-app UID network restrictions asynchronously via Shizuku.
     * Uses Android's `cmd netpolicy` / `cmd connectivity` commands (and `iptables` fallback when running as root UID 0).
     */
    private fun applyUidPolicy(
        uid: Int,
        packageName: String,
        wifiAllowed: Boolean,
        mobileAllowed: Boolean,
        backgroundBlocked: Boolean
    ): Boolean {
        if (!isValidPackageName(packageName) || !isValidUid(uid)) {
            Log.w(TAG, "Rejected invalid UID policy target: package='$packageName', uid=$uid")
            _diagnostics.value = _diagnostics.value.copy(
                lastCommand = "Rejected invalid target",
                lastResult = "Invalid package name or UID"
            )
            return false
        }
        if (_status.value != ShizukuStatus.READY) {
            _diagnostics.value = _diagnostics.value.copy(
                lastCommand = "Saved locally ($packageName)",
                lastResult = "Rule queued — start Shizuku to enforce"
            )
            return false
        }

        val blockAll = !wifiAllowed && !mobileAllowed
        val cmds = mutableListOf<String>()

        // Standard non-root ADB/Shizuku network policy controls
        if (blockAll || backgroundBlocked || !mobileAllowed) {
            cmds.add("cmd netpolicy add restrict-background-blacklist $uid")
        } else {
            cmds.add("cmd netpolicy remove restrict-background-blacklist $uid")
        }

        // Newer Android (12+) connectivity chain control for stricter package isolation
        if (blockAll) {
            cmds.add("cmd connectivity set-package-networking-enabled false $packageName")
        } else {
            cmds.add("cmd connectivity set-package-networking-enabled true $packageName")
        }

        // Optional iptables rules when Shizuku runs under root (uid == 0)
        if (_diagnostics.value.uid == 0) {
            cmds.add(
                if (!wifiAllowed) {
                    "iptables -I OUTPUT -m owner --uid-owner $uid -o wlan+ -j REJECT"
                } else {
                    "iptables -D OUTPUT -m owner --uid-owner $uid -o wlan+ -j REJECT 2>/dev/null || true"
                }
            )
            cmds.add(
                if (!mobileAllowed) {
                    "iptables -I OUTPUT -m owner --uid-owner $uid -o rmnet+ -j REJECT"
                } else {
                    "iptables -D OUTPUT -m owner --uid-owner $uid -o rmnet+ -j REJECT 2>/dev/null || true"
                }
            )
        }

        val combined = cmds.joinToString("; ")
        val (success, output) = execShell(combined)
        _diagnostics.value = _diagnostics.value.copy(
            lastCommand = combined.take(96),
            lastResult = if (success) "OK" else output.ifBlank { "Command returned non-zero" }
        )
        if (!success) {
            _lastError.value = "Policy update warning for $packageName"
        }
        return success
    }

    /**
     * Exports all Room firewall rules to a portable JSON string.
     */
    suspend fun exportRulesJson(): String = withContext(Dispatchers.IO) {
        val rules = appRuleDao.getAllRules()
        val array = JSONArray()
        rules.forEach { r ->
            array.put(
                JSONObject().apply {
                    put("packageName", r.packageName)
                    put("uid", r.uid)
                    put("appName", r.appName)
                    put("isSystemApp", r.isSystemApp)
                    put("wifiAllowed", r.wifiAllowed)
                    put("mobileAllowed", r.mobileAllowed)
                    put("backgroundBlocked", r.backgroundBlocked)
                    put("firewallMode", r.firewallMode)
                }
            )
        }
        JSONObject().apply {
            put("app", "AritraShield")
            put("version", 2)
            put("exportedAt", System.currentTimeMillis())
            put("rules", array)
        }.toString(2)
    }

    /**
     * Imports firewall rules from JSON and persists them to Room.
     */
    suspend fun importRulesJson(json: String): Int = withContext(Dispatchers.IO) {
        val root = JSONObject(json)
        val array = root.getJSONArray("rules")
        val imported = mutableListOf<AppRuleEntity>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val pkg = obj.getString("packageName").trim()
            val uid = obj.optInt("uid", 0)
            if (!isValidPackageName(pkg) || !isValidUid(uid)) {
                Log.w(TAG, "Skipped invalid rule in JSON import: package='$pkg', uid=$uid")
                continue
            }
            val wifi = obj.optBoolean("wifiAllowed", true)
            val mobile = obj.optBoolean("mobileAllowed", true)
            val bg = obj.optBoolean("backgroundBlocked", false)
            val fallbackMode = when {
                !wifi && !mobile -> "BLOCK"
                bg -> "SOFT_ALLOW"
                else -> "ALLOW"
            }
            val rawMode = obj.optString("firewallMode", fallbackMode).trim().uppercase()
            val mode = if (rawMode in ALLOWED_FIREWALL_MODES) rawMode else fallbackMode
            imported.add(
                AppRuleEntity(
                    packageName = pkg,
                    uid = uid,
                    appName = obj.optString("appName", pkg).take(128),
                    isSystemApp = obj.optBoolean("isSystemApp", false),
                    wifiAllowed = wifi,
                    mobileAllowed = mobile,
                    backgroundBlocked = bg,
                    firewallMode = mode
                )
            )
        }
        appRuleDao.upsertRules(imported)
        imported.size
    }

    /**
     * Executes a shell command via Shizuku's privileged process API (off the main thread).
     */
    fun execShell(command: String): Pair<Boolean, String> {
        val method = newProcessMethod ?: return false to "Shizuku.newProcess unavailable"
        return runCatching {
            val process = method.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null
            ) as ShizukuRemoteProcess

            val stdout = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
            val stderr = BufferedReader(InputStreamReader(process.errorStream)).use { it.readText() }
            val exitCode = process.waitFor()
            process.destroy()

            val output = (stdout + if (stderr.isNotBlank()) "\n$stderr" else "").trim()
            (exitCode == 0) to output
        }.getOrElse { ex ->
            Log.e(TAG, "Shizuku command failed: $command", ex)
            false to (ex.message ?: "Execution failed")
        }
    }
}
