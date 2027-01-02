package com.aritrashield.app.engine

/**
 * Reads the domain lists people actually use: hosts files ("0.0.0.0 ads.example"), plain domain
 * lists and the domain rules of Adblock filter lists ("||ads.example^", "@@||good.example^").
 * Rules about paths or page elements cannot be applied to DNS and are skipped, because blocking
 * their whole domain would break sites.
 */
object HostsParser {
    const val MAX_DOMAINS = 400_000

    private val SINK_ADDRESSES = setOf("0.0.0.0", "127.0.0.1", "::", "::1", "0:0:0:0:0:0:0:0")
    private val IGNORED_NAMES = setOf(
        "localhost.localdomain", "local.localdomain", "broadcasthost.localdomain", "0.0.0.0"
    )
    private val LABEL = Regex("^[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?$")
    private val DNS_SAFE_OPTIONS = setOf("important", "all", "third-party", "3p", "document", "doc", "popup")
    private val WHITESPACE = Regex("\\s+")

    class Result(val blocked: Set<String>, val allowed: Set<String>)

    fun parse(lines: Sequence<String>, limit: Int = MAX_DOMAINS): Result {
        val blocked = HashSet<String>()
        val allowed = HashSet<String>()
        for (raw in lines) {
            var line = raw.trim().removePrefix("\uFEFF")
            if (line.isEmpty() || line[0] == '#' || line[0] == '!' || line[0] == '[') continue
            // Element hiding rules ("site.com##.ad") are not comments after a domain.
            if ("##" in line || "#@#" in line || "#?#" in line) continue
            val comment = line.indexOf('#')
            if (comment >= 0) line = line.substring(0, comment).trim()

            if (line.startsWith("@@")) {
                adblockDomain(line.removePrefix("@@"))?.let { allowed.add(it) }
                continue
            }
            if (line.startsWith("||")) {
                adblockDomain(line)?.let { if (blocked.size < limit) blocked.add(it) }
                continue
            }
            val parts = line.split(WHITESPACE)
            if (parts.size >= 2) {
                // A hosts line can name several hosts. Other addresses are real mappings, not blocks.
                if (parts[0] in SINK_ADDRESSES) {
                    parts.drop(1).forEach { p -> domain(p)?.let { if (blocked.size < limit) blocked.add(it) } }
                }
            } else {
                domain(line)?.let { if (blocked.size < limit) blocked.add(it) }
            }
        }
        return Result(blocked, allowed)
    }

    private fun adblockDomain(rule: String): String? {
        if (!rule.startsWith("||")) return null
        val body = rule.substring(2)
        val options = body.substringAfter('$', "")
        if (options.isNotEmpty() && options.split(',').any { it !in DNS_SAFE_OPTIONS }) return null
        val pattern = body.substringBefore('$')
        val end = pattern.indexOf('^')
        if (end >= 0 && pattern.substring(end + 1).let { it.isNotEmpty() && it != "|" }) return null
        return domain(if (end >= 0) pattern.substring(0, end) else pattern)
    }

    /** The normalized domain, or null if [raw] is not one. */
    fun domain(raw: String): String? {
        val name = raw.trim().lowercase().trimEnd('.')
        if (name.length > 253 || '.' !in name || name in IGNORED_NAMES) return null
        val labels = name.split('.')
        if (!labels.all { LABEL.matches(it) }) return null
        if (labels.last().all { it.isDigit() }) return null // an IP address
        return name
    }
}
