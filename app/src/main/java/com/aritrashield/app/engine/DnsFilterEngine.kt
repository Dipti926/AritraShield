package com.aritrashield.app.engine

import android.content.Context
import android.net.VpnService
import android.util.Log
import com.aritrashield.app.data.local.BlocklistDao
import com.aritrashield.app.data.local.BlocklistEntity
import com.aritrashield.app.data.local.DnsLogDao
import com.aritrashield.app.data.local.DnsLogEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Compact 128 KB Bloom filter used as a zero-allocation fast-path rejector
 * before probing the full [HashSet] of blocked domains.
 */
private class DomainBloomFilter(private val bitSize: Int = 1 shl 20) {
    private val mask = bitSize - 1
    private val bits = BitSet(bitSize)

    fun add(domain: String) {
        val h1 = hash1(domain)
        val h2 = hash2(domain)
        bits.set((h1) and mask)
        bits.set((h1 + h2) and mask)
        bits.set((h1 + h2 * 2) and mask)
    }

    fun mightContain(domain: String): Boolean {
        val h1 = hash1(domain)
        val h2 = hash2(domain)
        return bits.get(h1 and mask) &&
            bits.get((h1 + h2) and mask) &&
            bits.get((h1 + h2 * 2) and mask)
    }

    private fun hash1(s: String): Int {
        var h = 0x811c9dc5.toInt()
        for (i in s.indices) {
            h = h xor s[i].code
            h *= 0x01000193
        }
        return h
    }

    private fun hash2(s: String): Int {
        var h = 5381
        for (i in s.indices) {
            h = ((h shl 5) + h) + s[i].code
        }
        return h
    }
}

data class ParsedDnsPacket(
    val srcIp: ByteArray,
    val dstIp: ByteArray,
    val srcPort: Int,
    val dstPort: Int,
    val ipHeaderLen: Int,
    val dnsPayload: ByteArray,
    val transactionId: Int,
    val domain: String,
    val queryType: Int,
    val questionEndOffset: Int
)

/**
 * No-root local DNS AdBlocker inspired by blockads-android.
 *
 * - Maintains an O(1) in-memory [HashSet] + [DomainBloomFilter] loaded from cached Room blocklists.
 * - Supports downloading and parsing remote hosts/AdBlock filter lists (StevenBlack, AdGuard DNS, EasyList).
 * - Honors user Whitelist and Blacklist overrides first.
 * - Builds fast `0.0.0.0` / `::` / `NXDOMAIN` responses for blocked queries and forwards allowed
 *   queries upstream via [VpnService.protect].
 */
class DnsFilterEngine(
    private val context: Context,
    private val blocklistDao: BlocklistDao,
    private val dnsLogDao: DnsLogDao
) {
    companion object {
        private const val TAG = "DnsFilterEngine"
        private const val UPSTREAM_PRIMARY = "1.1.1.1"
        private const val UPSTREAM_SECONDARY = "8.8.8.8"
        private const val DNS_PORT = 53
        private const val MAX_DOMAINS_PER_LIST = 180_000

        private val STARTER_BLOCKLIST = setOf(
            "googleads.g.doubleclick.net",
            "pagead2.googlesyndication.com",
            "adservice.google.com",
            "analytics.tiktok.com",
            "ads-api.tiktok.com",
            "telemetry.sdk.unity3d.com",
            "graph.facebook.com",
            "an.facebook.com",
            "ads.mopub.com",
            "metrics.icloud.com",
            "events.appsflyer.com",
            "app-measurement.com",
            "pixel.advertising.com",
            "ad.doubleclick.net"
        )
    }

    private val blocklistDir = File(context.filesDir, "blocklists").apply { mkdirs() }

    @Volatile
    private var enabled: Boolean = true

    @Volatile
    private var blockedDomains: HashSet<String> = HashSet(STARTER_BLOCKLIST)

    @Volatile
    private var bloomFilter: DomainBloomFilter = DomainBloomFilter().apply {
        STARTER_BLOCKLIST.forEach { add(it) }
    }

    private val userWhitelist = ConcurrentHashMap.newKeySet<String>()
    private val userBlacklist = ConcurrentHashMap.newKeySet<String>()

    private val sessionBlockedCount = AtomicLong(0L)
    private val sessionAllowedCount = AtomicLong(0L)

    private val _activeDomainCount = MutableStateFlow(STARTER_BLOCKLIST.size.toLong())
    val activeDomainCount: StateFlow<Long> = _activeDomainCount.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    fun setEnabled(isEnabled: Boolean) {
        enabled = isEnabled
    }

    fun getSessionBlockedCount(): Long = sessionBlockedCount.get()
    fun getSessionAllowedCount(): Long = sessionAllowedCount.get()

    fun setDomainOverride(rawDomain: String, blocked: Boolean) {
        val domain = normalizeDomain(rawDomain) ?: return
        if (blocked) {
            userWhitelist.remove(domain)
            userBlacklist.add(domain)
        } else {
            userBlacklist.remove(domain)
            userWhitelist.add(domain)
        }
    }

    /**
     * Checks whether [rawDomain] should be blocked in O(1) time.
     * Returns matched list reason, or null if allowed.
     */
    fun matchBlockedReason(rawDomain: String): String? {
        if (!enabled) return null
        val domain = normalizeDomain(rawDomain) ?: return null

        // Walk domain + parent suffixes (e.g. a.b.doubleclick.net -> b.doubleclick.net -> doubleclick.net)
        var candidate: String? = domain
        while (candidate != null) {
            if (userWhitelist.contains(candidate)) return null
            if (userBlacklist.contains(candidate)) return "Custom Blacklist"

            if (bloomFilter.mightContain(candidate) && blockedDomains.contains(candidate)) {
                return if (candidate == domain) "Filter List" else "Filter List ($candidate)"
            }

            val dotIdx = candidate.indexOf('.')
            candidate = if (dotIdx >= 0 && dotIdx < candidate.lastIndex) {
                candidate.substring(dotIdx + 1)
            } else {
                null
            }
        }
        return null
    }

    /**
     * Loads all cached blocklists from disk into the in-memory [HashSet] and [DomainBloomFilter].
     */
    suspend fun loadCachedBlocklists() = withContext(Dispatchers.IO) {
        val newSet = HashSet<String>(STARTER_BLOCKLIST)
        val newBloom = DomainBloomFilter()
        STARTER_BLOCKLIST.forEach { newBloom.add(it) }

        val enabledLists = blocklistDao.observeAll().first().filter { it.isEnabled }
        enabledLists.forEach { entity ->
            val file = cacheFileFor(entity)
            if (file.exists()) {
                file.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotBlank()) {
                            newSet.add(line)
                            newBloom.add(line)
                        }
                    }
                }
            }
        }

        blockedDomains = newSet
        bloomFilter = newBloom
        _activeDomainCount.value = newSet.size.toLong()
        Log.i(TAG, "Loaded ${newSet.size} domains into in-memory DNS filter")
    }

    /**
     * Downloads and parses all enabled remote blocklists from Room, caches them locally,
     * and atomically swaps the in-memory [HashSet] & [DomainBloomFilter].
     */
    suspend fun syncRemoteBlocklists(): Int = withContext(Dispatchers.IO) {
        if (_isSyncing.value) return@withContext 0
        _isSyncing.value = true
        var syncedCount = 0

        try {
            val lists = blocklistDao.observeAll().first().filter { it.isEnabled }
            for (entity in lists) {
                runCatching {
                    val domains = downloadAndParseList(entity.url)
                    if (domains.isNotEmpty()) {
                        val file = cacheFileFor(entity)
                        file.bufferedWriter().use { writer ->
                            domains.forEach { d ->
                                writer.write(d)
                                writer.newLine()
                            }
                        }
                        blocklistDao.insert(
                            entity.copy(
                                domainCount = domains.size.toLong(),
                                lastUpdated = System.currentTimeMillis()
                            )
                        )
                        syncedCount++
                    }
                }.onFailure { ex ->
                    Log.w(TAG, "Failed to sync blocklist ${entity.name}: ${ex.message}")
                }
            }
            loadCachedBlocklists()
        } finally {
            _isSyncing.value = false
        }
        syncedCount
    }

    private fun downloadAndParseList(urlStr: String): Set<String> {
        val result = HashSet<String>(16_384)
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 15_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "AritraShield/2.0")
        }

        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                var line: String? = reader.readLine()
                while (line != null && result.size < MAX_DOMAINS_PER_LIST) {
                    parseFilterLine(line)?.let { result.add(it) }
                    line = reader.readLine()
                }
            }
        } finally {
            conn.disconnect()
        }
        return result
    }

    /**
     * Parses hosts format (`0.0.0.0 example.com`, `127.0.0.1 example.com`),
     * AdBlock format (`||example.com^`), and plain domain lists.
     */
    internal fun parseFilterLine(raw: String): String? {
        var line = raw.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("!") || line.startsWith("[")) {
            return null
        }

        // Strip inline comments
        val hashIdx = line.indexOf('#')
        if (hashIdx >= 0) line = line.substring(0, hashIdx).trim()

        // AdBlock rule format: ||domain.com^
        if (line.startsWith("||")) {
            val withoutPrefix = line.removePrefix("||")
            val caretIdx = withoutPrefix.indexOfAny(charArrayOf('^', '/', '$'))
            val domain = if (caretIdx >= 0) withoutPrefix.substring(0, caretIdx) else withoutPrefix
            return normalizeDomain(domain)
        }

        // Hosts format: 0.0.0.0 domain.com or 127.0.0.1 domain.com
        val parts = line.split(Regex("\\s+"))
        if (parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1" || parts[0] == "::1")) {
            return normalizeDomain(parts[1])
        }

        // Plain domain line
        if (!line.contains(' ') && line.contains('.')) {
            return normalizeDomain(line)
        }

        return null
    }

    /**
     * Handles a raw IPv4 packet read from the TUN interface.
     * Returns a response IPv4+UDP DNS packet if this was a DNS query (UDP port 53), or null otherwise.
     */
    suspend fun processTunPacket(
        rawPacket: ByteArray,
        length: Int,
        vpnService: VpnService,
        dualLaneManager: DualLaneNetworkManager
    ): ByteArray? {
        val parsed = parseIpv4UdpDns(rawPacket, length) ?: return null
        val matchedReason = matchBlockedReason(parsed.domain)
        val isBlocked = matchedReason != null

        if (isBlocked) {
            sessionBlockedCount.incrementAndGet()
        } else {
            sessionAllowedCount.incrementAndGet()
        }

        // Persist DNS event to Room (non-blocking I/O)
        runCatching {
            dnsLogDao.insertLog(
                DnsLogEntity(
                    domain = parsed.domain,
                    packageName = "system.dns",
                    appName = "DNS Engine",
                    queryType = qtypeToString(parsed.queryType),
                    isBlocked = isBlocked,
                    matchedList = matchedReason,
                    timestamp = System.currentTimeMillis()
                )
            )
        }

        val dnsResponse = if (isBlocked) {
            buildBlockedDnsResponse(parsed)
        } else {
            forwardDnsQuery(parsed.dnsPayload, vpnService, dualLaneManager)
                ?: buildBlockedDnsResponse(parsed, useNxDomain = true)
        }

        return buildIpv4UdpPacket(
            srcIp = parsed.dstIp,
            dstIp = parsed.srcIp,
            srcPort = parsed.dstPort,
            dstPort = parsed.srcPort,
            payload = dnsResponse
        )
    }

    private fun forwardDnsQuery(
        query: ByteArray,
        vpnService: VpnService,
        dualLaneManager: DualLaneNetworkManager
    ): ByteArray? {
        val upstreams = listOf(UPSTREAM_PRIMARY, UPSTREAM_SECONDARY)
        for (upstream in upstreams) {
            var socket: DatagramSocket? = null
            var boundNet: android.net.Network? = null
            try {
                socket = DatagramSocket()
                vpnService.protect(socket)
                boundNet = dualLaneManager.bindDatagramSocket(socket)
                socket.soTimeout = 2500

                val serverAddr = InetAddress.getByName(upstream)
                socket.send(DatagramPacket(query, query.size, serverAddr, DNS_PORT))

                val respBuf = ByteArray(1500)
                val respPacket = DatagramPacket(respBuf, respBuf.size)
                socket.receive(respPacket)
                return respBuf.copyOf(respPacket.length)
            } catch (ex: Exception) {
                Log.w(TAG, "Upstream DNS $upstream failed: ${ex.message}")
            } finally {
                dualLaneManager.releaseSocketTrack(boundNet)
                runCatching { socket?.close() }
            }
        }
        return null
    }

    internal fun parseIpv4UdpDns(packet: ByteArray, length: Int): ParsedDnsPacket? {
        if (length < 28) return null
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null

        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (length < ihl + 8 + 12) return null

        val protocol = packet[9].toInt() and 0xFF
        if (protocol != 17) return null // UDP only

        val srcIp = packet.copyOfRange(12, 16)
        val dstIp = packet.copyOfRange(16, 20)

        val srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        if (dstPort != DNS_PORT) return null

        val udpLen = ((packet[ihl + 4].toInt() and 0xFF) shl 8) or (packet[ihl + 5].toInt() and 0xFF)
        val dnsStart = ihl + 8
        val dnsEnd = (ihl + udpLen).coerceAtMost(length)
        if (dnsEnd - dnsStart < 12) return null

        val dnsPayload = packet.copyOfRange(dnsStart, dnsEnd)
        val txId = ((dnsPayload[0].toInt() and 0xFF) shl 8) or (dnsPayload[1].toInt() and 0xFF)
        val qrFlag = (dnsPayload[2].toInt() and 0x80)
        if (qrFlag != 0) return null // Ignore responses

        // Parse QNAME
        var pos = 12
        val labels = mutableListOf<String>()
        while (pos < dnsPayload.size) {
            val labelLen = dnsPayload[pos].toInt() and 0xFF
            if (labelLen == 0) {
                pos++
                break
            }
            if ((labelLen and 0xC0) != 0) return null // Unexpected compression in query
            pos++
            if (pos + labelLen > dnsPayload.size) return null
            labels.add(String(dnsPayload, pos, labelLen, Charsets.US_ASCII))
            pos += labelLen
        }

        if (labels.isEmpty() || pos + 4 > dnsPayload.size) return null
        val qtype = ((dnsPayload[pos].toInt() and 0xFF) shl 8) or (dnsPayload[pos + 1].toInt() and 0xFF)
        val questionEnd = pos + 4

        return ParsedDnsPacket(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = srcPort,
            dstPort = dstPort,
            ipHeaderLen = ihl,
            dnsPayload = dnsPayload,
            transactionId = txId,
            domain = labels.joinToString(".").lowercase(),
            queryType = qtype,
            questionEndOffset = questionEnd
        )
    }

    private fun buildBlockedDnsResponse(
        parsed: ParsedDnsPacket,
        useNxDomain: Boolean = false
    ): ByteArray {
        val questionSection = parsed.dnsPayload.copyOfRange(12, parsed.questionEndOffset)
        val isA = parsed.queryType == 1
        val isAAAA = parsed.queryType == 28
        val includeAnswer = !useNxDomain && (isA || isAAAA)

        val answerLen = if (includeAnswer) (12 + if (isA) 4 else 16) else 0
        val buf = ByteBuffer.allocate(12 + questionSection.size + answerLen)

        // Header
        buf.putShort(parsed.transactionId.toShort())
        val flags = if (useNxDomain) 0x8183 else 0x8180 // QR=1, RD=1, RA=1, NXDOMAIN(3) or NOERROR(0)
        buf.putShort(flags.toShort())
        buf.putShort(1) // QDCOUNT
        buf.putShort(if (includeAnswer) 1 else 0) // ANCOUNT
        buf.putShort(0) // NSCOUNT
        buf.putShort(0) // ARCOUNT

        // Question
        buf.put(questionSection)

        // Answer: 0.0.0.0 or ::
        if (includeAnswer) {
            buf.putShort(0xC00C.toShort()) // Pointer to QNAME at offset 12
            buf.putShort(parsed.queryType.toShort())
            buf.putShort(1) // IN class
            buf.putInt(60) // TTL 60s
            if (isA) {
                buf.putShort(4)
                buf.put(byteArrayOf(0, 0, 0, 0))
            } else {
                buf.putShort(16)
                buf.put(ByteArray(16))
            }
        }
        return buf.array()
    }

    private fun buildIpv4UdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val totalLen = 20 + 8 + payload.size
        val out = ByteArray(totalLen)
        val buf = ByteBuffer.wrap(out)

        // IPv4 header
        buf.put(0x45.toByte()) // Version 4, IHL 5 (20 bytes)
        buf.put(0) // DSCP/ECN
        buf.putShort(totalLen.toShort())
        buf.putShort(0) // ID
        buf.putShort(0x4000.toShort()) // Don't fragment
        buf.put(64.toByte()) // TTL
        buf.put(17.toByte()) // UDP
        buf.putShort(0) // Checksum placeholder
        buf.put(srcIp)
        buf.put(dstIp)

        val ipChecksum = computeIpv4Checksum(out, 20)
        out[10] = ((ipChecksum ushr 8) and 0xFF).toByte()
        out[11] = (ipChecksum and 0xFF).toByte()

        // UDP header
        buf.putShort(srcPort.toShort())
        buf.putShort(dstPort.toShort())
        buf.putShort((8 + payload.size).toShort())
        buf.putShort(0) // Optional checksum for IPv4 UDP
        buf.put(payload)

        return out
    }

    private fun computeIpv4Checksum(header: ByteArray, len: Int): Int {
        var sum = 0
        var i = 0
        while (i < len) {
            val word = ((header[i].toInt() and 0xFF) shl 8) or (header[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun normalizeDomain(raw: String): String? {
        val cleaned = raw.trim().lowercase().trimEnd('.')
        if (cleaned.isEmpty() || cleaned.length > 253) return null
        if (cleaned == "localhost" || cleaned == "localhost.localdomain") return null
        if (!cleaned.contains('.')) return null
        return cleaned
    }

    private fun cacheFileFor(entity: BlocklistEntity): File {
        val safeName = entity.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").lowercase()
        return File(blocklistDir, "${entity.id}_$safeName.txt")
    }

    private fun qtypeToString(qtype: Int): String = when (qtype) {
        1 -> "A"
        28 -> "AAAA"
        5 -> "CNAME"
        12 -> "PTR"
        15 -> "MX"
        16 -> "TXT"
        33 -> "SRV"
        65 -> "HTTPS"
        else -> "TYPE$qtype"
    }
}
