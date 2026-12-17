package com.example.data.network

import android.net.Uri
import android.os.Trace
import com.example.model.CustomDnsConfig
import com.example.model.CustomDnsPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class DnsRuntimeStatus(val label: String) {
    WORKING("Working"),
    BLOCKED("Blocked"),
    FALLBACK("System Fallback"),
    INVALID_CONFIG("Invalid Config"),
    SYSTEM_DEFAULT("System Default")
}

data class DnsDiagnosticsSnapshot(
    val status: DnsRuntimeStatus = DnsRuntimeStatus.WORKING,
    val activePreset: CustomDnsPreset = CustomDnsPreset.ADGUARD,
    val blockedCount: Int = 0,
    val fallbackCount: Int = 0,
    val lastFallbackReason: String? = null,
    val updatedAtEpochMs: Long? = null
)

data class DnsPacketParseResult(
    val rcode: Int,
    val addresses: List<InetAddress>,
    val isSinkholed: Boolean
) {
    val isBlocked: Boolean
        get() = rcode == 3 || rcode == 5 || isSinkholed
}

data class CustomDnsTestResult(
    val endpoint: String,
    val reachable: Boolean,
    val latencyMs: Long,
    val adBlockingVerified: Boolean,
    val status: DnsRuntimeStatus,
    val message: String
)

/**
 * App-wide DNS-over-HTTPS (RFC 8484) resolver and DNS-based host filter.
 * - Wired into [HttpClientFactory] so all indexer searches and mirror checks resolve via Custom DoH,
 *   falling back to System DNS if the configured DoH endpoint is unreachable.
 * - Queried by [com.example.ui.browser] inside WebView.shouldInterceptRequest for DNS-based request
 *   filtering so blocked ad/tracker domains are dropped before loading.
 */
object CustomAppDns : Dns {
    private val DOH_MEDIA_TYPE = "application/dns-message".toMediaType()
    private const val CACHE_TTL_VALID_MS = 5 * 60 * 1000L
    private const val CACHE_TTL_BLOCKED_MS = 3 * 60 * 1000L
    internal const val MAX_CACHE_ENTRIES = 500
    private const val WEBVIEW_DOH_IO_TIMEOUT_MS = 600L
    private const val WEBVIEW_DOH_CALL_TIMEOUT_MS = 750L

    private val CLOUDFLARE_ESSENTIAL_HOSTS = setOf(
        "challenges.cloudflare.com",
        "static.cloudflareinsights.com"
    )

    private data class CachedEntry(
        val addresses: List<InetAddress>,
        val isBlocked: Boolean,
        val expiresAtMs: Long
    )

    private data class ConfigState(
        val generation: Long,
        val config: CustomDnsConfig,
        val activeDohHost: String
    )

    private data class InFlightKey(
        val generation: Long,
        val host: String
    )

    // Dedicated bootstrap client using System DNS so DoH requests never recurse into CustomAppDns.
    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(3500, TimeUnit.MILLISECONDS)
            .writeTimeout(3500, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    // Tightly bounded DoH client sharing pool/dispatcher for synchronous WebView shouldInterceptRequest checks.
    private val webViewDohClient: OkHttpClient by lazy {
        dohClient.newBuilder()
            .connectTimeout(WEBVIEW_DOH_IO_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(WEBVIEW_DOH_IO_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WEBVIEW_DOH_IO_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(WEBVIEW_DOH_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    @Volatile
    private var configState: ConfigState = ConfigState(
        generation = 1L,
        config = CustomDnsConfig(preset = CustomDnsPreset.ADGUARD),
        activeDohHost = extractHostLower(CustomDnsPreset.ADGUARD.dohUrl)
    )

    @Volatile
    internal var wireQueryOverride: ((hostname: String, dohUrl: String) -> DnsPacketParseResult?)? = null

    @Volatile
    internal var systemDnsOverride: Dns = Dns.SYSTEM

    @Volatile
    internal var cacheClockMs: () -> Long = { System.currentTimeMillis() }

    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, CachedEntry>(MAX_CACHE_ENTRIES + 16, 0.75f, true)
    private val inFlightLookups = ConcurrentHashMap<InFlightKey, CompletableFuture<CachedEntry?>>()

    // Aggregate privacy-safe telemetry counters (never store hostnames or endpoints)
    internal val cacheHitCount = AtomicLong(0L)
    internal val cacheMissCount = AtomicLong(0L)
    internal val cacheLruEvictionCount = AtomicLong(0L)
    internal val cacheExpiredEvictionCount = AtomicLong(0L)
    internal val coalescedWaitCount = AtomicLong(0L)

    private val _diagnostics = MutableStateFlow(DnsDiagnosticsSnapshot())
    val diagnostics: StateFlow<DnsDiagnosticsSnapshot> = _diagnostics.asStateFlow()

    fun currentConfig(): CustomDnsConfig = configState.config

    internal fun currentConfigGeneration(): Long = configState.generation

    internal fun currentCacheSize(): Int = synchronized(cacheLock) { cache.size }

    internal fun resetForTesting() {
        wireQueryOverride = null
        systemDnsOverride = Dns.SYSTEM
        cacheClockMs = { System.currentTimeMillis() }
        synchronized(cacheLock) {
            cache.clear()
            configState = ConfigState(
                generation = configState.generation + 1L,
                config = CustomDnsConfig(preset = CustomDnsPreset.ADGUARD),
                activeDohHost = extractHostLower(CustomDnsPreset.ADGUARD.dohUrl)
            )
        }
        inFlightLookups.values.forEach { it.complete(null) }
        inFlightLookups.clear()
        cacheHitCount.set(0L)
        cacheMissCount.set(0L)
        cacheLruEvictionCount.set(0L)
        cacheExpiredEvictionCount.set(0L)
        coalescedWaitCount.set(0L)
        _diagnostics.value = DnsDiagnosticsSnapshot()
    }

    fun configure(config: CustomDnsConfig) {
        val isInvalidCustom = config.preset == CustomDnsPreset.CUSTOM &&
            validateAndNormalizeDohEndpoint(config.customEndpoint) == null
        val sanitizedCustom = if (config.preset == CustomDnsPreset.CUSTOM) {
            validateAndNormalizeDohEndpoint(config.customEndpoint).orEmpty()
        } else {
            config.customEndpoint
        }
        val normalized = config.copy(customEndpoint = sanitizedCustom)
        val changed = synchronized(cacheLock) {
            val prev = configState
            val isChanged = normalized != prev.config
            configState = ConfigState(
                generation = if (isChanged) prev.generation + 1L else prev.generation,
                config = normalized,
                activeDohHost = extractHostLower(normalized.activeDohUrl)
            )
            if (isChanged) {
                cache.clear()
            }
            isChanged
        }
        val initialStatus = when {
            isInvalidCustom -> DnsRuntimeStatus.INVALID_CONFIG
            normalized.preset == CustomDnsPreset.SYSTEM -> DnsRuntimeStatus.SYSTEM_DEFAULT
            !normalized.isEnabled -> DnsRuntimeStatus.INVALID_CONFIG
            else -> DnsRuntimeStatus.WORKING
        }
        val now = cacheClockMs()
        _diagnostics.update { prev ->
            DnsDiagnosticsSnapshot(
                status = initialStatus,
                activePreset = normalized.preset,
                blockedCount = if (changed) 0 else prev.blockedCount,
                fallbackCount = if (changed) 0 else prev.fallbackCount,
                lastFallbackReason = if (initialStatus == DnsRuntimeStatus.INVALID_CONFIG) {
                    "Custom DoH endpoint is empty or not a valid public https:// resolver"
                } else {
                    null
                },
                updatedAtEpochMs = now
            )
        }
    }

    /**
     * Validates and normalizes a user-supplied Custom DNS-over-HTTPS endpoint.
     * Accepts either a full https:// URL (e.g. https://dns.nextdns.io/abc123) or a bare DoH hostname
     * (e.g. dns.adguard-dns.com -> https://dns.adguard-dns.com/dns-query).
     * Rejects non-HTTPS schemes, embedded credentials, whitespace, and private/loopback hosts.
     */
    fun validateAndNormalizeDohEndpoint(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        val lower = trimmed.lowercase(Locale.US)
        val hasExplicitScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(trimmed)
        if (hasExplicitScheme && !lower.startsWith("https://")) {
            return null
        }
        val candidate = if (lower.startsWith("https://")) {
            trimmed
        } else {
            val bare = trimmed.trimEnd('/')
            if (bare.contains('/')) "https://$bare" else "https://$bare/dns-query"
        }
        val parsed = runCatching { Uri.parse(candidate) }.getOrNull() ?: return null
        if (!parsed.scheme.equals("https", ignoreCase = true)) return null
        if (!parsed.userInfo.isNullOrEmpty()) return null
        val host = parsed.host?.trim()?.lowercase(Locale.US) ?: return null
        if (!host.contains('.') || host.startsWith('.') || host.endsWith('.') || host.length > 253) {
            return null
        }
        if (isPrivateOrLocalHost(host)) return null
        return candidate
    }

    private fun isPrivateOrLocalHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".localhost")) {
            return true
        }
        if (host == "::1" || host == "0.0.0.0" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) {
            return true
        }
        val ipv4Parts = host.split('.')
        if (ipv4Parts.size == 4 && ipv4Parts.all { it.toIntOrNull() in 0..255 }) {
            val a = ipv4Parts[0].toInt()
            val b = ipv4Parts[1].toInt()
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 169 && b == 254) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
        }
        return false
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val cleanHost = hostname.trim().lowercase(Locale.US).trimEnd('.')
        val snapshot = configState
        val cfg = snapshot.config
        if (cfg.preset == CustomDnsPreset.CUSTOM && cfg.activeDohUrl.isBlank()) {
            recordFallback(cfg.preset, "Invalid DoH configuration; using System DNS")
            return systemDnsOverride.lookup(hostname)
        }
        if (!cfg.isEnabled || cleanHost.isBlank() || cleanHost == snapshot.activeDohHost || isIpLiteral(cleanHost)) {
            return systemDnsOverride.lookup(hostname)
        }

        val entry = resolveWithCache(
            cleanHost = cleanHost,
            dohUrl = cfg.activeDohUrl,
            generation = snapshot.generation,
            isWebViewFilter = false
        )
        if (entry != null) {
            if (entry.isBlocked) {
                recordBlockedHost(cfg.preset)
                throw UnknownHostException("Blocked by Custom DNS (${cfg.preset.displayName})")
            }
            if (entry.addresses.isNotEmpty()) {
                recordWorking(cfg.preset)
                return entry.addresses
            }
        }
        // Fail open to system DNS on transient DoH connectivity issues so app search remains usable.
        recordFallback(cfg.preset, "DoH resolver unavailable — fell back to System DNS")
        return systemDnsOverride.lookup(hostname)
    }

    /**
     * Checks whether a host requested by the in-app WebView is blocked by the active Custom DoH server.
     * Safe to invoke from WebViewClient.shouldInterceptRequest (background IO threads).
     */
    fun isHostBlockedByCustomDns(rawHost: String, isMainFrame: Boolean = false): Boolean {
        val snapshot = configState
        val cfg = snapshot.config
        if (!cfg.isEnabled) return false
        val cleanHost = rawHost.trim().lowercase(Locale.US).trimEnd('.')
        if (cleanHost.isBlank() || cleanHost == snapshot.activeDohHost || isIpLiteral(cleanHost)) return false
        if (cleanHost in CLOUDFLARE_ESSENTIAL_HOSTS) return false
        val entry = resolveWithCache(
            cleanHost = cleanHost,
            dohUrl = cfg.activeDohUrl,
            generation = snapshot.generation,
            isWebViewFilter = true
        )
        if (entry == null) {
            recordFallback(cfg.preset, "DoH filter unavailable — allowing WebView fallback")
            return false
        }
        if (isMainFrame && !entry.isBlocked) return false
        if (entry.isBlocked) {
            recordBlockedHost(cfg.preset)
        }
        return entry.isBlocked
    }

    private fun recordWorking(preset: CustomDnsPreset) {
        val now = cacheClockMs()
        _diagnostics.update { cur ->
            cur.copy(
                status = DnsRuntimeStatus.WORKING,
                activePreset = preset,
                lastFallbackReason = null,
                updatedAtEpochMs = now
            )
        }
    }

    private fun recordBlockedHost(preset: CustomDnsPreset) {
        val now = cacheClockMs()
        _diagnostics.update { cur ->
            cur.copy(
                status = DnsRuntimeStatus.BLOCKED,
                activePreset = preset,
                blockedCount = cur.blockedCount + 1,
                updatedAtEpochMs = now
            )
        }
    }

    private fun recordFallback(preset: CustomDnsPreset, reason: String) {
        val now = cacheClockMs()
        val isInvalid = preset == CustomDnsPreset.CUSTOM && configState.config.activeDohUrl.isBlank()
        _diagnostics.update { cur ->
            cur.copy(
                status = if (isInvalid) DnsRuntimeStatus.INVALID_CONFIG else DnsRuntimeStatus.FALLBACK,
                activePreset = preset,
                fallbackCount = cur.fallbackCount + 1,
                lastFallbackReason = reason,
                updatedAtEpochMs = now
            )
        }
    }

    /**
     * Tests the currently active Custom DNS endpoint by resolving a benign domain (example.com)
     * and checking whether a known ad domain (doubleclick.net) is blocked.
     */
    fun testEndpoint(config: CustomDnsConfig): CustomDnsTestResult {
        if (config.preset == CustomDnsPreset.SYSTEM) {
            return CustomDnsTestResult(
                endpoint = "System Default",
                reachable = true,
                latencyMs = 0L,
                adBlockingVerified = false,
                status = DnsRuntimeStatus.SYSTEM_DEFAULT,
                message = "Using System Default DNS (no DoH or DNS ad filtering)"
            )
        }
        val endpoint = if (config.preset == CustomDnsPreset.CUSTOM) {
            validateAndNormalizeDohEndpoint(config.customEndpoint)
        } else {
            config.preset.dohUrl
        }
        if (endpoint.isNullOrBlank()) {
            _diagnostics.update {
                it.copy(
                    status = DnsRuntimeStatus.INVALID_CONFIG,
                    activePreset = config.preset,
                    lastFallbackReason = "Invalid HTTPS DoH URL or hostname",
                    updatedAtEpochMs = System.currentTimeMillis()
                )
            }
            return CustomDnsTestResult(
                endpoint = config.customEndpoint,
                reachable = false,
                latencyMs = 0L,
                adBlockingVerified = false,
                status = DnsRuntimeStatus.INVALID_CONFIG,
                message = "Invalid Config: enter a valid public https:// DoH URL or hostname"
            )
        }

        val start = System.currentTimeMillis()
        val benign = queryDohWire("example.com", endpoint)
        val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
        if (benign == null) {
            _diagnostics.update {
                it.copy(
                    status = DnsRuntimeStatus.FALLBACK,
                    activePreset = config.preset,
                    lastFallbackReason = "DoH probe failed — search falls back to System DNS",
                    updatedAtEpochMs = System.currentTimeMillis()
                )
            }
            return CustomDnsTestResult(
                endpoint = endpoint,
                reachable = false,
                latencyMs = latency,
                adBlockingVerified = false,
                status = DnsRuntimeStatus.FALLBACK,
                message = "DoH unreachable • app search falls back to System DNS"
            )
        }
        if (benign.isBlocked || benign.addresses.isEmpty()) {
            _diagnostics.update {
                it.copy(
                    status = DnsRuntimeStatus.BLOCKED,
                    activePreset = config.preset,
                    updatedAtEpochMs = System.currentTimeMillis()
                )
            }
            return CustomDnsTestResult(
                endpoint = endpoint,
                reachable = false,
                latencyMs = latency,
                adBlockingVerified = false,
                status = DnsRuntimeStatus.BLOCKED,
                message = "Resolver blocked test domain (${latency}ms)"
            )
        }

        val adCheck = queryDohWire("doubleclick.net", endpoint)
        val blocksAds = adCheck?.isBlocked == true
        val summary = if (blocksAds) {
            "Working (${latency}ms) • Test ad host blocked"
        } else {
            "Working (${latency}ms) • Encrypted DoH active (no ad filter)"
        }
        _diagnostics.update {
            it.copy(
                status = DnsRuntimeStatus.WORKING,
                activePreset = config.preset,
                lastFallbackReason = null,
                updatedAtEpochMs = System.currentTimeMillis()
            )
        }
        return CustomDnsTestResult(
            endpoint = endpoint,
            reachable = true,
            latencyMs = latency,
            adBlockingVerified = blocksAds,
            status = DnsRuntimeStatus.WORKING,
            message = summary
        )
    }

    private fun getCachedLocked(cleanHost: String, nowMs: Long): CachedEntry? {
        val cached = cache[cleanHost] ?: return null
        if (cached.expiresAtMs <= nowMs) {
            cache.remove(cleanHost)
            cacheExpiredEvictionCount.incrementAndGet()
            return null
        }
        return cached
    }

    private fun putCachedLocked(cleanHost: String, entry: CachedEntry, nowMs: Long) {
        if (cache.size >= MAX_CACHE_ENTRIES && !cache.containsKey(cleanHost)) {
            val expiredIter = cache.entries.iterator()
            while (expiredIter.hasNext()) {
                if (expiredIter.next().value.expiresAtMs <= nowMs) {
                    expiredIter.remove()
                    cacheExpiredEvictionCount.incrementAndGet()
                }
            }
            val lruIter = cache.entries.iterator()
            while (cache.size >= MAX_CACHE_ENTRIES && lruIter.hasNext()) {
                lruIter.next()
                lruIter.remove()
                cacheLruEvictionCount.incrementAndGet()
            }
        }
        cache[cleanHost] = entry
    }

    private fun resolveWithCache(
        cleanHost: String,
        dohUrl: String,
        generation: Long,
        isWebViewFilter: Boolean
    ): CachedEntry? {
        val now = cacheClockMs()
        synchronized(cacheLock) {
            getCachedLocked(cleanHost, now)?.let { cached ->
                cacheHitCount.incrementAndGet()
                return cached
            }
        }
        cacheMissCount.incrementAndGet()

        val inFlightKey = InFlightKey(generation, cleanHost)
        val leaderFuture = CompletableFuture<CachedEntry?>()
        val existingFuture = inFlightLookups.putIfAbsent(inFlightKey, leaderFuture)
        if (existingFuture != null) {
            coalescedWaitCount.incrementAndGet()
            return try {
                val shared = if (isWebViewFilter) {
                    existingFuture.get(WEBVIEW_DOH_CALL_TIMEOUT_MS + 100L, TimeUnit.MILLISECONDS)
                } else {
                    existingFuture.get()
                }
                if (configState.generation == generation) shared else null
            } catch (_: Exception) {
                null
            }
        }

        Trace.beginSection("mv_dns_wire_lookup")
        var resolved: CachedEntry? = null
        try {
            val recheckNow = cacheClockMs()
            val cached = synchronized(cacheLock) { getCachedLocked(cleanHost, recheckNow) }
            if (cached != null) {
                resolved = cached
                return cached
            }

            val parsed = queryDohWire(cleanHost, dohUrl, isWebViewFilter = isWebViewFilter)
            if (parsed != null && configState.generation == generation) {
                val ttl = if (parsed.isBlocked) CACHE_TTL_BLOCKED_MS else CACHE_TTL_VALID_MS
                val writeNow = cacheClockMs()
                val entry = CachedEntry(
                    addresses = parsed.addresses,
                    isBlocked = parsed.isBlocked,
                    expiresAtMs = writeNow + ttl
                )
                synchronized(cacheLock) {
                    if (configState.generation == generation) {
                        putCachedLocked(cleanHost, entry, writeNow)
                        resolved = entry
                    }
                }
            }
            return resolved
        } finally {
            leaderFuture.complete(resolved)
            inFlightLookups.remove(inFlightKey, leaderFuture)
            Trace.endSection()
        }
    }

    private fun queryDohWire(
        hostname: String,
        dohUrl: String,
        isWebViewFilter: Boolean = false
    ): DnsPacketParseResult? {
        wireQueryOverride?.let { override ->
            return override(hostname, dohUrl)
        }
        val queryBytes = buildDnsQueryPacket(hostname, qtype = 1) ?: return null
        val request = Request.Builder()
            .url(dohUrl)
            .post(queryBytes.toRequestBody(DOH_MEDIA_TYPE))
            .header("Accept", "application/dns-message")
            .header("Content-Type", "application/dns-message")
            .build()

        val client = if (isWebViewFilter) webViewDohClient else dohClient
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val bodyBytes = response.body?.bytes() ?: return null
                parseDnsResponsePacket(bodyBytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Builds a standard RFC 1035 / RFC 8484 DNS query packet for [hostname] and [qtype] (1=A, 28=AAAA).
     */
    fun buildDnsQueryPacket(hostname: String, qtype: Int = 1): ByteArray? {
        val clean = hostname.trim().lowercase(Locale.US).trimEnd('.')
        if (clean.isBlank() || clean.length > 253) return null
        val labels = clean.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 }) return null

        val out = ByteArrayOutputStream(64)
        // Header: ID=0x0000, Flags=0x0100 (standard query + recursion desired), QDCOUNT=1, AN/NS/AR=0
        out.write(0x00); out.write(0x00)
        out.write(0x01); out.write(0x00)
        out.write(0x00); out.write(0x01)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)

        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.size > 63) return null
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00) // Root label terminator
        out.write((qtype shr 8) and 0xFF)
        out.write(qtype and 0xFF)
        out.write(0x00); out.write(0x01) // QCLASS = IN
        return out.toByteArray()
    }

    /**
     * Parses an RFC 1035 / RFC 8484 DNS wire response packet, extracting RCODE, A/AAAA addresses,
     * and detecting ad-blocking sinkhole responses (0.0.0.0, ::, 127.0.0.1, ::1, NXDOMAIN).
     */
    fun parseDnsResponsePacket(data: ByteArray): DnsPacketParseResult? {
        if (data.size < 12) return null
        val flags = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val rcode = flags and 0x0F
        val qdCount = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val anCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)

        if (rcode == 3 || rcode == 5) {
            return DnsPacketParseResult(rcode = rcode, addresses = emptyList(), isSinkholed = false)
        }

        var offset = 12
        repeat(qdCount) {
            offset = skipDnsName(data, offset) ?: return null
            if (offset + 4 > data.size) return null
            offset += 4 // QTYPE + QCLASS
        }

        val validAddresses = mutableListOf<InetAddress>()
        var sawSinkhole = false

        repeat(anCount) {
            offset = skipDnsName(data, offset) ?: return null
            if (offset + 10 > data.size) return null
            val type = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            val rdLength = ((data[offset + 8].toInt() and 0xFF) shl 8) or (data[offset + 9].toInt() and 0xFF)
            offset += 10
            if (offset + rdLength > data.size) return null

            if (type == 1 && rdLength == 4) {
                val rawIp = data.copyOfRange(offset, offset + 4)
                val isZero = rawIp[0] == 0.toByte() && rawIp[1] == 0.toByte() && rawIp[2] == 0.toByte() && rawIp[3] == 0.toByte()
                val isLoopback = rawIp[0] == 127.toByte() && rawIp[1] == 0.toByte() && rawIp[2] == 0.toByte() && rawIp[3] == 1.toByte()
                if (isZero || isLoopback) {
                    sawSinkhole = true
                } else {
                    runCatching { InetAddress.getByAddress(rawIp) }.getOrNull()?.let(validAddresses::add)
                }
            } else if (type == 28 && rdLength == 16) {
                val rawIp = data.copyOfRange(offset, offset + 16)
                val isZero = rawIp.all { it == 0.toByte() }
                val isLoopback = rawIp.take(15).all { it == 0.toByte() } && rawIp[15] == 1.toByte()
                if (isZero || isLoopback) {
                    sawSinkhole = true
                } else {
                    runCatching { InetAddress.getByAddress(rawIp) }.getOrNull()?.let(validAddresses::add)
                }
            }
            offset += rdLength
        }

        return DnsPacketParseResult(
            rcode = rcode,
            addresses = validAddresses,
            isSinkholed = sawSinkhole && validAddresses.isEmpty()
        )
    }

    private fun skipDnsName(data: ByteArray, startOffset: Int): Int? {
        var offset = startOffset
        var steps = 0
        while (offset < data.size && steps < 128) {
            steps++
            val len = data[offset].toInt() and 0xFF
            if (len == 0) return offset + 1
            if ((len and 0xC0) == 0xC0) {
                return if (offset + 2 <= data.size) offset + 2 else null
            }
            offset += 1 + len
        }
        return null
    }

    private fun extractHostLower(url: String): String {
        if (url.isBlank()) return ""
        return runCatching { Uri.parse(url).host?.lowercase(Locale.US).orEmpty() }.getOrDefault("")
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
    }
}
