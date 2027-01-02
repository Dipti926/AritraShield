package com.aritrashield.app.firewall

import com.aritrashield.app.data.local.AppRuleEntity
import com.aritrashield.app.data.model.AppFirewallMode

/**
 * Turns the saved per-app rules into what the tunnel enforces: a mask of the links an app may use.
 * Needs no root and no Shizuku; Android 10 or newer, where the app that owns a connection is known.
 */
object FirewallPolicy {
    const val WIFI = 1
    const val MOBILE = 2
    const val ALL = WIFI or MOBILE

    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*$")

    /** Package names end up in shell commands, so anything else is refused. */
    fun isValidPackageName(name: String): Boolean = name.length <= 255 && PACKAGE_NAME.matches(name)

    fun linkMask(rule: AppRuleEntity): Int {
        if (rule.firewallMode == AppFirewallMode.BLOCK.name) return 0
        return (if (rule.wifiAllowed) WIFI else 0) or (if (rule.mobileAllowed) MOBILE else 0)
    }

    /**
     * uid -> allowed links, for every restricted app. [uidOf] looks the package up on this device
     * (imported rules carry another device's uids). Apps that share a uid get the strictest rule.
     */
    fun restrictions(rules: List<AppRuleEntity>, uidOf: (String) -> Int?): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        for (rule in rules) {
            val mask = linkMask(rule)
            if (mask == ALL) continue
            val uid = uidOf(rule.packageName) ?: continue
            out[uid] = (out[uid] ?: ALL) and mask
        }
        return out
    }

    /**
     * Whether the tunnel has to carry all traffic to enforce [restrictions]. Fully blocked apps need
     * not, when the system blocks them itself through Shizuku.
     */
    fun needsTunnel(restrictions: Map<Int, Int>, systemBlocks: Boolean): Boolean =
        restrictions.values.any { it != 0 || !systemBlocks }

    fun needsMobile(restrictions: Map<Int, Int>): Boolean = restrictions.values.any { it == MOBILE }

    fun toJson(restrictions: Map<Int, Int>): String =
        restrictions.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
}
