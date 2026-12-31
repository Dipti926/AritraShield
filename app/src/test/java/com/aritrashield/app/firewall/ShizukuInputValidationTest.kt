package com.aritrashield.app.firewall

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuInputValidationTest {

    @Test
    fun validPrivateDnsHostnamesAccepted() {
        assertTrue(ShizukuFirewallManager.isValidPrivateDnsHostname("dns.adguard-dns.com"))
        assertTrue(ShizukuFirewallManager.isValidPrivateDnsHostname("one.one.one.one"))
        assertTrue(ShizukuFirewallManager.isValidPrivateDnsHostname("dns.quad9.net"))
        assertTrue(ShizukuFirewallManager.isValidPrivateDnsHostname("a1b2.dns.nextdns.io"))
    }

    @Test
    fun invalidOrInjectedPrivateDnsHostnamesRejected() {
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname(""))
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname("localhost"))
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname("dns.example.com; id"))
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname("dns.example.com && whoami"))
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname("dns.example.com\$(id)"))
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname("dns.example.com`id`"))
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname("dns.example.com\nid"))
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname("-bad.example.com"))
        assertFalse(ShizukuFirewallManager.isValidPrivateDnsHostname("dns..example.com"))
    }

    @Test
    fun validPackageNamesAccepted() {
        assertTrue(ShizukuFirewallManager.isValidPackageName("com.android.chrome"))
        assertTrue(ShizukuFirewallManager.isValidPackageName("org.mozilla.firefox"))
        assertTrue(ShizukuFirewallManager.isValidPackageName("com.example.app_v2"))
    }

    @Test
    fun invalidOrInjectedPackageNamesRejected() {
        assertFalse(ShizukuFirewallManager.isValidPackageName(""))
        assertFalse(ShizukuFirewallManager.isValidPackageName("chrome"))
        assertFalse(ShizukuFirewallManager.isValidPackageName("com.example.app; reboot"))
        assertFalse(ShizukuFirewallManager.isValidPackageName("com.example.app && id"))
        assertFalse(ShizukuFirewallManager.isValidPackageName("com.example.app\$(whoami)"))
        assertFalse(ShizukuFirewallManager.isValidPackageName("com.example.app|cat /etc/passwd"))
        assertFalse(ShizukuFirewallManager.isValidPackageName("123.invalid.pkg"))
    }

    @Test
    fun uidValidation() {
        assertTrue(ShizukuFirewallManager.isValidUid(0))
        assertTrue(ShizukuFirewallManager.isValidUid(10234))
        assertFalse(ShizukuFirewallManager.isValidUid(-1))
        assertFalse(ShizukuFirewallManager.isValidUid(-100))
    }
}
