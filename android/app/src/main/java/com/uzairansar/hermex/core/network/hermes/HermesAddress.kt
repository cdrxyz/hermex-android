package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.network.CustomHeader
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import java.util.Locale

/**
 * URL parser and header sanitizer for Direct Hermes hosts (`hermes serve`, `hermes dashboard`,
 * and gateway-hosted Hermes Webapp). Mirrors iOS `BotConnection.address(_:)` and `HermesHeaders`.
 */
object HermesAddress {
    private val STRIP_BOUNDARY_SEGMENTS = setOf("login", "auth", "api", "chat", "sessions")
    private const val MAX_PREFIX_LENGTH = 256

    /**
     * Parses and normalizes a user-entered Hermes host address, supporting:
     * - `ws://` -> `http://`, `wss://` -> `https://`
     * - Schemeless addresses: defaults to `http://` for loopback, `.local`, single-label hosts,
     *   RFC 1918 private IPv4, link-local, Tailscale CGNAT (`100.64.0.0/10`), and IPv6 ULA/link-local;
     *   defaults to `https://` for everything else.
     * - Optional URL subpath prefix (e.g. `https://example.com/hermes`), stripping any trailing
     *   `/login`, `/auth`, `/api`, `/chat`, `/sessions` segments and anything after them.
     * - Rejects embedded credentials, invalid schemes, whitespace, quotes, angle brackets, `//`, `..`.
     */
    fun parse(rawInput: String): HttpUrl {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Enter a server URL.")
        }
        if (trimmed.any { it.isWhitespace() || it == '"' || it == '\'' || it == '<' || it == '>' }) {
            throw IllegalArgumentException("Server URL contains invalid characters.")
        }

        val withScheme = when {
            trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring(5)
            trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring(6)
            trimmed.contains("://") -> trimmed
            else -> {
                val hostCandidate = extractHostCandidate(trimmed)
                val defaultScheme = if (shouldDefaultToHttp(hostCandidate)) "http" else "https"
                "$defaultScheme://$trimmed"
            }
        }

        val schemeSeparator = withScheme.indexOf("://")
        val scheme = if (schemeSeparator > 0) withScheme.substring(0, schemeSeparator).lowercase(Locale.ROOT) else ""
        if (scheme != "http" && scheme != "https") {
            throw IllegalArgumentException("Only http:// and https:// server addresses are supported.")
        }

        val parsed = withScheme.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Enter a valid server URL.")

        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw IllegalArgumentException("Remove username and password from the server URL.")
        }

        val rawPath = parsed.encodedPath
        if (rawPath.contains("//")) {
            throw IllegalArgumentException("Server URL path cannot contain empty segments.")
        }

        val segments = parsed.pathSegments.filter { it.isNotEmpty() }
        val keptSegments = mutableListOf<String>()
        for (segment in segments) {
            if (segment == "." || segment == ".." || segment.any { it.isWhitespace() || it == '"' || it == '\'' || it == '<' || it == '>' }) {
                throw IllegalArgumentException("Server URL path contains invalid segments.")
            }
            if (segment.lowercase(Locale.ROOT) in STRIP_BOUNDARY_SEGMENTS) {
                break
            }
            keptSegments += segment
        }

        val decodedPrefix = if (keptSegments.isEmpty()) "" else "/" + keptSegments.joinToString("/")
        if (decodedPrefix.length > MAX_PREFIX_LENGTH) {
            throw IllegalArgumentException("Server URL path prefix is too long.")
        }

        val builder = parsed.newBuilder()
            .encodedQuery(null)
            .fragment(null)
            .encodedPath("/")
        keptSegments.forEach { builder.addPathSegment(it) }
        return builder.build()
    }

    /**
     * Returns true when [url] has a non-empty subpath prefix (e.g. `https://example.com/hermes`).
     */
    fun hasSubpathPrefix(url: HttpUrl): Boolean =
        url.pathSegments.any { it.isNotEmpty() }

    /**
     * Normalized path prefix without trailing slash (empty string for root URLs, e.g. `"/hermes"`).
     */
    fun pathPrefix(url: HttpUrl): String {
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        return if (segments.isEmpty()) "" else "/" + segments.joinToString("/")
    }

    /**
     * Canonical server registry ID for [url]:
     * - Root URLs keep `"scheme://host[:port]/"` (100% compatible with existing WebUI server IDs).
     * - Subpath URLs preserve the exact case-sensitive prefix without trailing slash, e.g. `"https://example.com/hermes"`.
     */
    fun canonicalServerId(url: HttpUrl): String {
        val clean = url.newBuilder()
            .encodedQuery(null)
            .fragment(null)
            .build()
        return if (hasSubpathPrefix(clean)) {
            clean.toString().trimEnd('/')
        } else {
            clean.newBuilder().encodedPath("/").build().toString()
        }
    }

    /**
     * Resolves an API path (starting with `/` or relative) under [baseUrl]'s subpath prefix.
     */
    fun resolveUrl(baseUrl: HttpUrl, relativePath: String, queryParameters: Map<String, String?> = emptyMap()): HttpUrl {
        val cleanPath = relativePath.trimStart('/')
        val builder = baseUrl.newBuilder()
            .encodedQuery(null)
            .fragment(null)
        // Ensure existing prefix segments are kept without empty trailing segment duplication
        val existingSegments = baseUrl.pathSegments.filter { it.isNotEmpty() }
        builder.encodedPath("/")
        existingSegments.forEach { builder.addPathSegment(it) }
        if (cleanPath.isNotEmpty()) {
            cleanPath.split('/').filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
        }
        queryParameters.forEach { (key, value) ->
            if (value != null) {
                builder.addQueryParameter(key, value)
            }
        }
        return builder.build()
    }

    /**
     * Builds a `ws://` or `wss://` URL string matching [baseUrl]'s scheme and subpath prefix.
     */
    fun resolveWebSocketUrl(baseUrl: HttpUrl, relativePath: String, queryParameters: Map<String, String?> = emptyMap()): String {
        val httpUrl = resolveUrl(baseUrl, relativePath, queryParameters)
        val wsScheme = if (httpUrl.isHttps) "wss" else "ws"
        val raw = httpUrl.toString()
        val separator = raw.indexOf("://")
        return if (separator > 0) "$wsScheme${raw.substring(separator)}" else raw
    }

    /**
     * Returns true when [target] has the exact same `(scheme, host, port)` origin as [origin],
     * treating `ws`/`http` and `wss`/`https` as equivalent schemes.
     */
    fun isSameOrigin(origin: HttpUrl, target: HttpUrl): Boolean {
        val originSecure = origin.isHttps
        val targetSecure = target.isHttps
        return originSecure == targetSecure &&
            origin.host.equals(target.host, ignoreCase = true) &&
            origin.port == target.port
    }

    private fun extractHostCandidate(schemeless: String): String {
        val authority = schemeless.substringBefore('/').substringBefore('?').substringBefore('#')
        val withoutUserInfo = authority.substringAfter('@')
        return if (withoutUserInfo.startsWith("[")) {
            withoutUserInfo.substringAfter('[').substringBefore(']')
        } else {
            withoutUserInfo.substringBefore(':')
        }
    }

    internal fun shouldDefaultToHttp(host: String): Boolean {
        val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        if (normalized == "localhost" || normalized.endsWith(".localhost") || normalized.endsWith(".local")) {
            return true
        }
        // Single-label hostname (no dot and not an IPv6 literal)
        if (!normalized.contains('.') && !normalized.contains(':')) {
            return true
        }
        return isPrivateOrTailscaleIp(normalized)
    }

    private fun isPrivateOrTailscaleIp(host: String): Boolean {
        val looksLikeIp = host.all { it.isDigit() || it == '.' } || host.contains(':')
        if (!looksLikeIp) return false
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        val bytes = addr.address
        return when (bytes.size) {
            4 -> isPrivateOrTailscaleIpv4(bytes)
            16 -> isPrivateOrLoopbackIpv6(bytes)
            else -> false
        }
    }

    private fun isPrivateOrTailscaleIpv4(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return b0 == 10 || // 10.0.0.0/8
            b0 == 127 || // 127.0.0.0/8
            (b0 == 172 && b1 in 16..31) || // 172.16.0.0/12
            (b0 == 192 && b1 == 168) || // 192.168.0.0/16
            (b0 == 169 && b1 == 254) || // 169.254.0.0/16 link-local
            (b0 == 100 && b1 in 64..127) // 100.64.0.0/10 Tailscale CGNAT
    }

    private fun isPrivateOrLoopbackIpv6(bytes: ByteArray): Boolean {
        // ::1 loopback
        val isLoopback = (0 until 15).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
        if (isLoopback) return true
        // fc00::/7 ULA
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if ((b0 and 0xFE) == 0xFC) return true
        // fe80::/10 link-local
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
        // ::ffff:a.b.c.d IPv4-mapped IPv6
        val isIpv4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
        if (isIpv4Mapped) {
            return isPrivateOrTailscaleIpv4(bytes.copyOfRange(12, 16))
        }
        return false
    }
}

/**
 * Validates and filters custom headers for Direct Hermes connections (mirrors iOS `HermesHeaders`).
 */
object HermesHeaders {
    private val FORBIDDEN_NAMES = setOf(
        "host",
        "connection",
        "upgrade",
        "content-length",
        "transfer-encoding",
        "te",
        "trailer",
        "keep-alive",
        "proxy-connection",
        "proxy-authorization",
        "cookie",
        "origin",
        "x-forwarded-prefix",
        "x-hermes-session-token",
    )

    fun validate(
        headers: List<CustomHeader>,
        forBrowserSignIn: Boolean = false,
    ): List<CustomHeader> {
        val result = mutableListOf<CustomHeader>()
        for (header in headers) {
            val name = header.name.trim()
            val value = header.value.trim()
            if (name.isEmpty()) continue
            val lower = name.lowercase(Locale.ROOT)
            if (lower in FORBIDDEN_NAMES || lower.startsWith("sec-websocket-")) {
                throw IllegalArgumentException("Header '$name' is managed by Hermex and cannot be overridden.")
            }
            if (name.any { it == '\r' || it == '\n' || it == ':' } || value.any { it == '\r' || it == '\n' }) {
                throw IllegalArgumentException("Header '$name' contains invalid characters.")
            }
            if (lower == "authorization") {
                if (forBrowserSignIn) {
                    throw IllegalArgumentException("Remove the custom Authorization header to use browser sign-in.")
                }
                if (value.startsWith("Bearer ", ignoreCase = true)) {
                    throw IllegalArgumentException("Bearer Authorization headers cannot be set as custom headers.")
                }
            }
            result += CustomHeader(name = name, value = value)
        }
        return result
    }

    /**
     * Permissive filter used at request-send time so stored headers never crash outgoing calls.
     */
    fun filterSafe(
        headers: List<CustomHeader>,
        forBrowserSignIn: Boolean = false,
    ): List<CustomHeader> = headers.mapNotNull { header ->
        val name = header.name.trim()
        val value = header.value.trim()
        val lower = name.lowercase(Locale.ROOT)
        when {
            name.isEmpty() -> null
            lower in FORBIDDEN_NAMES || lower.startsWith("sec-websocket-") -> null
            name.any { it == '\r' || it == '\n' || it == ':' } || value.any { it == '\r' || it == '\n' } -> null
            lower == "authorization" && (forBrowserSignIn || value.startsWith("Bearer ", ignoreCase = true)) -> null
            else -> CustomHeader(name = name, value = value)
        }
    }
}
