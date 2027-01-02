package com.aritrashield.app.firewall

import com.aritrashield.app.data.local.AppRuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallPolicyTest {
    private fun rule(pkg: String, wifi: Boolean = true, mobile: Boolean = true, mode: String = "ALLOW") =
        AppRuleEntity(packageName = pkg, uid = 0, appName = pkg, wifiAllowed = wifi, mobileAllowed = mobile, firewallMode = mode)

    private val uids = mapOf("a.blocked" to 1, "b.wifi" to 2, "c.mobile" to 3, "d.free" to 4, "e.shared" to 2)

    @Test
    fun restrictionsUseThisDevicesUidsAndTheStrictestRule() {
        val got = FirewallPolicy.restrictions(
            listOf(
                rule("a.blocked", mode = "BLOCK"),
                rule("b.wifi", mobile = false),
                rule("c.mobile", wifi = false),
                rule("d.free"),
                rule("not.installed", mode = "BLOCK")
            ),
            uids::get
        )
        assertEquals(mapOf(1 to 0, 2 to FirewallPolicy.WIFI, 3 to FirewallPolicy.MOBILE), got)
        val shared = FirewallPolicy.restrictions(listOf(rule("b.wifi", mobile = false), rule("e.shared", wifi = false)), uids::get)
        assertEquals(mapOf(2 to 0), shared)
    }

    @Test
    fun tunnelIsNeededUnlessTheSystemDoesAllTheBlocking() {
        assertFalse(FirewallPolicy.needsTunnel(emptyMap(), systemBlocks = false))
        assertTrue(FirewallPolicy.needsTunnel(mapOf(1 to 0), systemBlocks = false))
        assertFalse(FirewallPolicy.needsTunnel(mapOf(1 to 0), systemBlocks = true))
        assertTrue(FirewallPolicy.needsTunnel(mapOf(1 to FirewallPolicy.WIFI), systemBlocks = true))
        assertEquals("""{"1":0,"2":1}""", FirewallPolicy.toJson(linkedMapOf(1 to 0, 2 to 1)))
    }

    @Test
    fun shellUnsafePackageNamesAreRefused() {
        assertTrue(FirewallPolicy.isValidPackageName("com.android.chrome"))
        assertTrue(FirewallPolicy.isValidPackageName("android"))
        listOf("", "a.b; reboot", "a.b\$(id)", "a.b`id`", "a b", "1.b", "a..b").forEach {
            assertFalse(it, FirewallPolicy.isValidPackageName(it))
        }
    }
}
