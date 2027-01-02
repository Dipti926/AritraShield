package com.aritrashield.app.engine

import android.content.Context
import android.net.VpnService
import android.util.Log
import com.aritrashield.app.data.local.BlocklistDao
import com.aritrashield.app.data.local.BlocklistEntity
import com.aritrashield.app.data.local.DnsLogDao
import com.aritrashield.app.data.local.DnsLogEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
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
        bits.set(h1 and mask)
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

private data class ParsedDnsQuestion(
    val transactionId: Int,
    val domain: String,
    val queryType: Int,
    val questionEndOffset: Int
)

private data class DnsCacheEntry(
    val response: ByteArray,
    val expiresAtMs: Long
)

/**
 * High-speed async DNS AdBlocker & resolver.
 *
 * - Maintains an O(1) in-memory [HashSet] + [DomainBloomFilter] loaded from cached Room blocklists.
 * - Honors persisted user Whitelist and Blacklist overrides first.
 * - Answers AAAA queries with empty NOERROR so apps use IPv4 inside the tunnel (keeps bonding working over CLAT/464XLAT).
 * - Uses a 1024-entry, 30s response cache for instant repeat lookups.
 * - Forwards allowed queries asynchronously over protected, lane-bound UDP sockets with 1.5s timeout and fallback lane retry.
 * - Batches DNS log inserts into Room every ~1s via a non-blocking [Channel] and trims old rows to keep storage bounded.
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
        private const val UPSTREAM_TIMEOUT_MS = 1500
        /** Cache files are rewritten with this prefix for a list's exceptions. */
        private const val ALLOW_PREFIX = "@@"
        private const val MAX_FILE_CHARS = 30_000_000
        const val FILE_SCHEME = "file:"
        private const val CACHE_MAX_ENTRIES = 1024
        private const val CACHE_TTL_MS = 30_000L
        private const val LOG_FLUSH_INTERVAL_MS = 1000L
        private const val MAX_LOG_ROWS = 2000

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
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logChannel = Channel<DnsLogEntity>(capacity = 512)
    private val flushCounter = AtomicInteger(0)

    private val responseCache = object : LinkedHashMap<String, DnsCacheEntry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DnsCacheEntry>?): Boolean {
            return size > CACHE_MAX_ENTRIES
        }
    }

    @Volatile
    private var enabled: Boolean = true

    @Volatile
    private var blockedDomains: HashSet<String> = HashSet(STARTER_BLOCKLIST)

    @Volatile
    private var bloomFilter: DomainBloomFilter = DomainBloomFilter().apply {
        STARTER_BLOCKLIST.forEach { add(it) }
    }

    @Volatile
    private var listExceptions: Set<String> = emptySet()

    private val userWhitelist = ConcurrentHashMap.newKeySet<String>()
    private val userBlacklist = ConcurrentHashMap.newKeySet<String>()

    private val sessionBlockedCount = AtomicLong(0L)
    private val sessionAllowedCount = AtomicLong(0L)

    private val _activeDomainCount = MutableStateFlow(STARTER_BLOCKLIST.size.toLong())
    val activeDomainCount: StateFlow<Long> = _activeDomainCount.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    init {
        startLogBatchWriter()
    }

    private fun startLogBatchWriter() {
        engineScope.launch {
            val batch = ArrayList<DnsLogEntity>(64)
            for (first in logChannel) {
                batch.add(first)
                // Brief coalesce window to batch bursts into a single Room transaction.
                delay(LOG_FLUSH_INTERVAL_MS)
                while (batch.size < 128) {
                    val next = logChannel.tryReceive().getOrNull() ?: break
                    batch.add(next)
                }
                runCatching { dnsLogDao.insertLogs(batch) }
                batch.clear()
                if (flushCounter.incrementAndGet() % 30 == 0) {
                    runCatching { dnsLogDao.trimOldLogs(MAX_LOG_ROWS) }
                }
            }
        }
    }

    fun setEnabled(isEnabled: Boolean) {
        enabled = isEnabled
    }

    fun getSessionBlockedCount(): Long = sessionBlockedCount.get()
    fun getSessionAllowedCount(): Long = sessionAllowedCount.get()

    fun loadUserOverrides(whitelist: Set<String>, blacklist: Set<String>) {
        userWhitelist.clear()
        whitelist.mapNotNull { normalizeDomain(it) }.forEach { userWhitelist.add(it) }
        userBlacklist.clear()
        blacklist.mapNotNull { normalizeDomain(it) }.forEach { userBlacklist.add(it) }
        synchronized(responseCache) { responseCache.clear() }
    }

    fun setDomainOverride(rawDomain: String, blocked: Boolean) {
        val domain = normalizeDomain(rawDomain) ?: return
        if (blocked) {
            userWhitelist.remove(domain)
            userBlacklist.add(domain)
        } else {
            userBlacklist.remove(domain)
            userWhitelist.add(domain)
        }
        synchronized(responseCache) {
            responseCache.entries.removeAll { it.key.startsWith("$domain|") }
        }
    }

    /**
     * Returns all active blocked domains (blocklists + user blacklist) as newline-separated text
     * for loading into the native Go `dnsblock` filter inside the VPN tunnel.
     */
    fun exportBlockedDomainsText(): String {
        val merged = HashSet<String>(blockedDomains.size + userBlacklist.size)
        merged.addAll(blockedDomains)
        merged.addAll(userBlacklist)
        return merged.joinToString("\n")
    }

    /**
     * Returns user-whitelisted domains as newline-separated text for the native Go `dnsblock` filter.
     */
    fun exportWhitelistText(): String =
        (userWhitelist + listExceptions.filterNot { userBlacklist.contains(it) }).joinToString("\n")

    /**
     * Checks whether [rawDomain] should be blocked in O(1) time.
     * Returns matched list reason, or null if allowed.
     */
    fun matchBlockedReason(rawDomain: String): String? {
        if (!enabled) return null
        val domain = normalizeDomain(rawDomain) ?: return null

        var candidate: String? = domain
        while (candidate != null) {
            if (userWhitelist.contains(candidate)) return null
            if (userBlacklist.contains(candidate)) return "Custom Blacklist"
            if (listExceptions.contains(candidate)) return null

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
     * DNS-in, DNS-out async resolver used by both UDP and TCP DNS handlers in [LocalSocksServer].
     */
    suspend fun resolve(
        queryPayload: ByteArray,
        vpnService: VpnService,
        dualLaneManager: DualLaneNetworkManager,
        suppressIpv6: Boolean = true
    ): ByteArray {
        val parsed = parseDnsQuestion(queryPayload)
            ?: return forwardDnsQuery(queryPayload, vpnService, dualLaneManager)
                ?: buildServFail(queryPayload)

        // Return empty NOERROR for AAAA only inside Full-Tunnel mode so bonding stays IPv4-consistent.
        // In Zero-Copy DNS-Only mode, native kernel IPv6 works at full speed with zero proxy overhead.
        if (suppressIpv6 && parsed.queryType == 28) {
            return buildEmptyNoError(queryPayload, parsed)
        }

        val matchedReason = matchBlockedReason(parsed.domain)
        val isBlocked = matchedReason != null

        if (isBlocked) {
            sessionBlockedCount.incrementAndGet()
            enqueueLog(parsed.domain, parsed.queryType, isBlocked = true, matchedReason = matchedReason)
            return buildBlockedDnsResponse(queryPayload, parsed)
        }

        sessionAllowedCount.incrementAndGet()
        enqueueLog(parsed.domain, parsed.queryType, isBlocked = false, matchedReason = null)

        val cacheKey = "${parsed.domain}|${parsed.queryType}"
        val now = System.currentTimeMillis()
        val cached = synchronized(responseCache) {
            val entry = responseCache[cacheKey]
            if (entry != null && entry.expiresAtMs > now) entry.response else null
        }
        if (cached != null) {
            return patchTransactionId(cached, parsed.transactionId)
        }

        val upstreamResp = withContext(Dispatchers.IO) {
            forwardDnsQuery(queryPayload, vpnService, dualLaneManager)
        } ?: return buildServFail(queryPayload) // "try again", never "this site does not exist"

        if (upstreamResp.size >= 12) {
            val rcode = upstreamResp[3].toInt() and 0x0F
            if (rcode == 0) {
                synchronized(responseCache) {
                    responseCache[cacheKey] = DnsCacheEntry(
                        response = upstreamResp.copyOf(),
                        expiresAtMs = now + CACHE_TTL_MS
                    )
                }
            }
        }

        return upstreamResp
    }

    private fun enqueueLog(domain: String, qtype: Int, isBlocked: Boolean, matchedReason: String?) {
        logChannel.trySend(
            DnsLogEntity(
                domain = domain,
                packageName = "system.dns",
                appName = "DNS Engine",
                queryType = qtypeToString(qtype),
                isBlocked = isBlocked,
                matchedList = matchedReason,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    private fun forwardDnsQuery(
        query: ByteArray,
        vpnService: VpnService,
        dualLaneManager: DualLaneNetworkManager
    ): ByteArray? {
        val networks = dualLaneManager.currentTracked().map { it.network }
        val candidates: List<android.net.Network?> = networks.ifEmpty { listOf(null) }
        val upstreams = arrayOf(UPSTREAM_PRIMARY, UPSTREAM_SECONDARY)

        for (network in candidates) {
            for (server in upstreams) {
                val resp = queryUpstream(query, server, network, vpnService)
                if (resp != null) return resp
            }
        }
        return null
    }

    private fun queryUpstream(
        query: ByteArray,
        upstreamIp: String,
        network: android.net.Network?,
        vpnService: VpnService
    ): ByteArray? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            vpnService.protect(socket)
            network?.bindSocket(socket)
            socket.soTimeout = UPSTREAM_TIMEOUT_MS

            val serverAddr = InetAddress.getByName(upstreamIp)
            socket.send(DatagramPacket(query, query.size, serverAddr, DNS_PORT))

            val respBuf = ByteArray(1500)
            val respPacket = DatagramPacket(respBuf, respBuf.size)
            socket.receive(respPacket)
            respBuf.copyOf(respPacket.length)
        } catch (ex: Exception) {
            Log.d(TAG, "Upstream DNS $upstreamIp failed: ${ex.message}")
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * Loads all cached blocklists from disk into the in-memory [HashSet] and [DomainBloomFilter].
     */
    suspend fun loadCachedBlocklists() = withContext(Dispatchers.IO) {
        val newSet = HashSet<String>(STARTER_BLOCKLIST)
        val newBloom = DomainBloomFilter()
        STARTER_BLOCKLIST.forEach { newBloom.add(it) }

        val enabledLists = blocklistDao.observeAll().first().filter { it.isEnabled }
        val exceptions = HashSet<String>()
        enabledLists.forEach { entity ->
            val file = cacheFileFor(entity)
            if (file.exists()) {
                file.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.startsWith(ALLOW_PREFIX)) {
                            exceptions.add(line.substring(ALLOW_PREFIX.length))
                        } else if (line.isNotBlank()) {
                            newSet.add(line)
                            newBloom.add(line)
                        }
                    }
                }
            }
        }
        listExceptions = exceptions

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
            // Imported files have nothing to download; their copy is already in place.
            val lists = blocklistDao.observeAll().first()
                .filter { it.isEnabled && !it.url.startsWith(FILE_SCHEME) }
            for (entity in lists) {
                runCatching {
                    val parsed = downloadAndParseList(entity.url)
                    if (parsed.blocked.isNotEmpty()) {
                        writeCache(entity, parsed)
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

    private suspend fun writeCache(entity: BlocklistEntity, parsed: HostsParser.Result) {
        cacheFileFor(entity).bufferedWriter().use { writer ->
            parsed.blocked.forEach { writer.write(it); writer.newLine() }
            parsed.allowed.forEach { writer.write(ALLOW_PREFIX + it); writer.newLine() }
        }
        blocklistDao.insert(
            entity.copy(domainCount = parsed.blocked.size.toLong(), lastUpdated = System.currentTimeMillis())
        )
    }

    /** Adds a hosts file picked on the device. Returns the number of domains, 0 if it has none. */
    suspend fun importHostsFile(name: String, input: InputStream): Int = withContext(Dispatchers.IO) {
        val parsed = input.bufferedReader().use { HostsParser.parse(boundedLines(it)) }
        if (parsed.blocked.isEmpty()) return@withContext 0
        // The id is part of the cache file's name, so it has to be fixed before writing.
        val entity = BlocklistEntity(
            id = System.currentTimeMillis(),
            name = name.take(60),
            url = FILE_SCHEME + name.take(120),
            description = "Imported hosts file",
            isEnabled = true,
            isCustom = true
        )
        writeCache(entity, parsed)
        loadCachedBlocklists()
        parsed.blocked.size
    }

    fun deleteCache(entity: BlocklistEntity) {
        cacheFileFor(entity).delete()
    }

    /** Lines of at most a sensible total size, so a wrong file cannot exhaust memory. */
    private fun boundedLines(reader: BufferedReader): Sequence<String> = sequence {
        var total = 0L
        val line = StringBuilder()
        while (total < MAX_FILE_CHARS) {
            val c = reader.read()
            if (c < 0) break
            total++
            if (c == '\n'.code) {
                yield(line.toString())
                line.setLength(0)
            } else if (line.length < 2048) {
                line.append(c.toChar())
            }
        }
        if (line.isNotEmpty()) yield(line.toString())
    }

    private fun downloadAndParseList(urlStr: String): HostsParser.Result {
        val url = URL(urlStr.trim())
        require(url.protocol.equals("https", ignoreCase = true)) { "Only https:// lists are downloaded" }
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 15_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "AritraShield")
        }

        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            return BufferedReader(InputStreamReader(conn.inputStream)).use { HostsParser.parse(boundedLines(it)) }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseDnsQuestion(dnsPayload: ByteArray): ParsedDnsQuestion? {
        if (dnsPayload.size < 12) return null
        val txId = ((dnsPayload[0].toInt() and 0xFF) shl 8) or (dnsPayload[1].toInt() and 0xFF)
        val qrFlag = dnsPayload[2].toInt() and 0x80
        if (qrFlag != 0) return null

        var pos = 12
        val labels = ArrayList<String>(4)
        while (pos < dnsPayload.size) {
            val labelLen = dnsPayload[pos].toInt() and 0xFF
            if (labelLen == 0) {
                pos++
                break
            }
            if ((labelLen and 0xC0) != 0) return null
            pos++
            if (pos + labelLen > dnsPayload.size) return null
            labels.add(String(dnsPayload, pos, labelLen, Charsets.US_ASCII))
            pos += labelLen
        }

        if (labels.isEmpty() || pos + 4 > dnsPayload.size) return null
        val qtype = ((dnsPayload[pos].toInt() and 0xFF) shl 8) or (dnsPayload[pos + 1].toInt() and 0xFF)
        val questionEnd = pos + 4

        return ParsedDnsQuestion(
            transactionId = txId,
            domain = labels.joinToString(".").lowercase(),
            queryType = qtype,
            questionEndOffset = questionEnd
        )
    }

    private fun buildEmptyNoError(queryPayload: ByteArray, parsed: ParsedDnsQuestion): ByteArray {
        val questionSection = queryPayload.copyOfRange(12, parsed.questionEndOffset)
        val buf = ByteBuffer.allocate(12 + questionSection.size)
        buf.putShort(parsed.transactionId.toShort())
        buf.putShort(0x8180.toShort()) // QR=1, RD=1, RA=1, NOERROR
        buf.putShort(1) // QDCOUNT
        buf.putShort(0) // ANCOUNT = 0
        buf.putShort(0) // NSCOUNT
        buf.putShort(0) // ARCOUNT
        buf.put(questionSection)
        return buf.array()
    }

    private fun buildServFail(queryPayload: ByteArray): ByteArray {
        val out = queryPayload.copyOf()
        if (out.size >= 4) {
            out[2] = 0x81.toByte()
            out[3] = 0x82.toByte() // SERVFAIL
        }
        return out
    }

    private fun patchTransactionId(response: ByteArray, txId: Int): ByteArray {
        val copy = response.copyOf()
        if (copy.size >= 2) {
            copy[0] = ((txId ushr 8) and 0xFF).toByte()
            copy[1] = (txId and 0xFF).toByte()
        }
        return copy
    }

    private fun buildBlockedDnsResponse(
        queryPayload: ByteArray,
        parsed: ParsedDnsQuestion,
        useNxDomain: Boolean = false
    ): ByteArray {
        val questionSection = queryPayload.copyOfRange(12, parsed.questionEndOffset)
        val isA = parsed.queryType == 1
        val isAAAA = parsed.queryType == 28
        val includeAnswer = !useNxDomain && (isA || isAAAA)

        val answerLen = if (includeAnswer) (12 + if (isA) 4 else 16) else 0
        val buf = ByteBuffer.allocate(12 + questionSection.size + answerLen)

        buf.putShort(parsed.transactionId.toShort())
        val flags = if (useNxDomain) 0x8183 else 0x8180
        buf.putShort(flags.toShort())
        buf.putShort(1)
        buf.putShort(if (includeAnswer) 1 else 0)
        buf.putShort(0)
        buf.putShort(0)
        buf.put(questionSection)

        if (includeAnswer) {
            buf.putShort(0xC00C.toShort())
            buf.putShort(parsed.queryType.toShort())
            buf.putShort(1)
            buf.putInt(60)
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
