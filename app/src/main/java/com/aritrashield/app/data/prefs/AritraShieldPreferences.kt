package com.aritrashield.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aritrashield.app.data.model.DualLaneMode
import com.aritrashield.app.data.model.PowerProfile
import com.aritrashield.app.data.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "aritrashield_prefs")

class AritraShieldPreferences(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val ADBLOCK_ENABLED = booleanPreferencesKey("adblock_enabled")
        val DUAL_LANE_ENABLED = booleanPreferencesKey("dual_lane_enabled")
        val DUAL_LANE_MODE = stringPreferencesKey("dual_lane_mode")
        val POWER_PROFILE = stringPreferencesKey("power_profile")
        val ENGINE_AUTO_START = booleanPreferencesKey("engine_auto_start")
        val DNS_WHITELIST = stringSetPreferencesKey("dns_whitelist")
        val DNS_BLACKLIST = stringSetPreferencesKey("dns_blacklist")
        val PRIVATE_DNS_ENABLED = booleanPreferencesKey("private_dns_enabled")
        val PRIVATE_DNS_HOST = stringPreferencesKey("private_dns_host")
        val SHOW_SPEED_IN_STATUS_BAR = booleanPreferencesKey("show_speed_in_status_bar")
        val SHOW_LIVE_NOTIFICATION = booleanPreferencesKey("show_live_notification")
        val BLOCK_QUIC = booleanPreferencesKey("block_quic")
        val BYPASSED_PACKAGES = stringSetPreferencesKey("bypassed_packages")
        val KEEP_CELLULAR_STANDBY_SCREEN_OFF = booleanPreferencesKey("keep_cellular_standby_screen_off")
        val BOOST_PROFILE = stringPreferencesKey("boost_profile")
    }

    val themeMode: Flow<ThemeMode> = context.dataStore.data.map { prefs ->
        val raw = prefs[Keys.THEME_MODE] ?: ThemeMode.SYSTEM.name
        runCatching { ThemeMode.valueOf(raw) }.getOrDefault(ThemeMode.SYSTEM)
    }

    val dynamicColor: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.DYNAMIC_COLOR] ?: true
    }

    val adBlockEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.ADBLOCK_ENABLED] ?: true
    }

    val dualLaneEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.DUAL_LANE_ENABLED] ?: false
    }

    val dualLaneMode: Flow<DualLaneMode> = context.dataStore.data.map { prefs ->
        val raw = prefs[Keys.DUAL_LANE_MODE] ?: DualLaneMode.SMART_BALANCE.name
        runCatching { DualLaneMode.valueOf(raw) }.getOrDefault(DualLaneMode.SMART_BALANCE)
    }

    val powerProfile: Flow<PowerProfile> = context.dataStore.data.map { prefs ->
        val raw = prefs[Keys.POWER_PROFILE] ?: PowerProfile.ULTRA_ECO.name
        runCatching { PowerProfile.valueOf(raw) }.getOrDefault(PowerProfile.ULTRA_ECO)
    }

    val engineAutoStart: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.ENGINE_AUTO_START] ?: false
    }

    val dnsWhitelist: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.DNS_WHITELIST] ?: emptySet()
    }

    val dnsBlacklist: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.DNS_BLACKLIST] ?: emptySet()
    }

    val privateDnsEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.PRIVATE_DNS_ENABLED] ?: false
    }

    val privateDnsHost: Flow<String> = context.dataStore.data.map { prefs ->
        prefs[Keys.PRIVATE_DNS_HOST] ?: "dns.adguard-dns.com"
    }

    val showSpeedInStatusBar: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.SHOW_SPEED_IN_STATUS_BAR] ?: true
    }

    val showLiveNotification: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.SHOW_LIVE_NOTIFICATION] ?: true
    }

    val blockQuic: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.BLOCK_QUIC] ?: false
    }

    val bypassedPackages: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.BYPASSED_PACKAGES] ?: emptySet()
    }

    val keepCellularStandbyScreenOff: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.KEEP_CELLULAR_STANDBY_SCREEN_OFF] ?: false
    }

    val boostProfile: Flow<com.aritrashield.app.network.BoostProfile> = context.dataStore.data.map { prefs ->
        val raw = prefs[Keys.BOOST_PROFILE] ?: com.aritrashield.app.network.BoostProfile.ECO_BOOST.name
        runCatching { com.aritrashield.app.network.BoostProfile.valueOf(raw) }
            .getOrDefault(com.aritrashield.app.network.BoostProfile.ECO_BOOST)
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DYNAMIC_COLOR] = enabled }
    }

    suspend fun setAdBlockEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ADBLOCK_ENABLED] = enabled }
    }

    suspend fun setDualLaneEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DUAL_LANE_ENABLED] = enabled }
    }

    suspend fun setDualLaneMode(mode: DualLaneMode) {
        context.dataStore.edit { it[Keys.DUAL_LANE_MODE] = mode.name }
    }

    suspend fun setPowerProfile(profile: PowerProfile) {
        context.dataStore.edit { it[Keys.POWER_PROFILE] = profile.name }
    }

    suspend fun setEngineAutoStart(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ENGINE_AUTO_START] = enabled }
    }

    suspend fun setPrivateDnsConfig(enabled: Boolean, host: String) {
        context.dataStore.edit {
            it[Keys.PRIVATE_DNS_ENABLED] = enabled
            it[Keys.PRIVATE_DNS_HOST] = host.trim().lowercase().ifBlank { "dns.adguard-dns.com" }
        }
    }

    suspend fun setShowSpeedInStatusBar(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_SPEED_IN_STATUS_BAR] = enabled }
    }

    suspend fun setShowLiveNotification(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_LIVE_NOTIFICATION] = enabled }
    }

    suspend fun setBlockQuic(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BLOCK_QUIC] = enabled }
    }

    suspend fun setKeepCellularStandbyScreenOff(enabled: Boolean) {
        context.dataStore.edit { it[Keys.KEEP_CELLULAR_STANDBY_SCREEN_OFF] = enabled }
    }

    suspend fun setBoostProfile(profile: com.aritrashield.app.network.BoostProfile) {
        context.dataStore.edit { it[Keys.BOOST_PROFILE] = profile.name }
    }

    suspend fun toggleBypassedPackage(pkg: String, bypassed: Boolean) {
        context.dataStore.edit { prefs ->
            val next = (prefs[Keys.BYPASSED_PACKAGES] ?: emptySet()).toMutableSet()
            if (bypassed) next.add(pkg) else next.remove(pkg)
            prefs[Keys.BYPASSED_PACKAGES] = next
        }
    }

    suspend fun setDnsDomainOverride(domain: String, blocked: Boolean) {
        val normalized = domain.trim().lowercase().trimEnd('.')
        if (normalized.isEmpty()) return
        context.dataStore.edit { prefs ->
            val white = (prefs[Keys.DNS_WHITELIST] ?: emptySet()).toMutableSet()
            val black = (prefs[Keys.DNS_BLACKLIST] ?: emptySet()).toMutableSet()
            if (blocked) {
                white.remove(normalized)
                black.add(normalized)
            } else {
                black.remove(normalized)
                white.add(normalized)
            }
            prefs[Keys.DNS_WHITELIST] = white
            prefs[Keys.DNS_BLACKLIST] = black
        }
    }
}
