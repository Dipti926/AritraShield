package com.aritrashield.app.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class HostsParserTest {
    private fun parse(text: String) = HostsParser.parse(text.lineSequence())

    @Test
    fun hostsFormat() {
        val got = parse(
            """
            # comment
            127.0.0.1 localhost
            0.0.0.0 0.0.0.0
            0.0.0.0 ads.example.com tracker.example.net  # two hosts
            127.0.0.1	Telemetry.Example.ORG.
            :: v6.example.com
            192.168.1.5 nas.home.lan
            """.trimIndent()
        )
        assertEquals(
            setOf("ads.example.com", "tracker.example.net", "telemetry.example.org", "v6.example.com"),
            got.blocked
        )
    }

    @Test
    fun adblockAndPlainLists() {
        val got = parse(
            """
            [Adblock Plus 2.0]
            ! comment
            ||ads.example.com^
            ||important.example.com^${'$'}important
            ||path.example.com/banner.js
            ||after.example.com^*.gif
            ||script.example.com^${'$'}script
            news.example.com##.ad-box
            @@||good.ads.example.com^
            plain.example.com
            1.2.3.4
            not a domain
            """.trimIndent()
        )
        assertEquals(setOf("ads.example.com", "important.example.com", "plain.example.com"), got.blocked)
        assertEquals(setOf("good.ads.example.com"), got.allowed)
    }

    @Test
    fun limitIsRespected() {
        assertEquals(2, HostsParser.parse(sequenceOf("a.com", "b.com", "c.com"), limit = 2).blocked.size)
    }
}
