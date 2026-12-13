package com.uzairansar.hermex.ui.onboarding

import com.uzairansar.hermex.core.network.hermes.HermesAddress
import com.uzairansar.hermex.core.network.hermes.ServerKind

/**
 * Pure helpers for the Connect screen's server-type toggle and separate host/port fields.
 * Kept free of Android/Compose dependencies so the parsing rules are unit-testable on the JVM.
 */
internal object OnboardingServerFields {
    const val HERMES_DEFAULT_PORT = 9119
    const val WEBUI_DEFAULT_PORT = 8787

    fun defaultPort(kind: ServerKind): Int = when (kind) {
        ServerKind.HERMES -> HERMES_DEFAULT_PORT
        ServerKind.WEBUI -> WEBUI_DEFAULT_PORT
    }

    fun defaultPortString(kind: ServerKind): String = defaultPort(kind).toString()

    // Matches an explicit ":port" after the scheme (so "://" is never mistaken for a port),
    // including IPv6 literals like [::1]:9119. The lookahead keeps path/query/fragment intact.
    private val EMBEDDED_PORT = Regex(":(\\d{1,5})(?=[/?#]|$)")

    /**
     * Splits an explicit `:port` out of a pasted or typed server URL.
     * Returns the URL without the port and the port string, or the input unchanged with null
     * when no valid explicit port is present.
     */
    fun extractEmbeddedPort(raw: String): Pair<String, String?> {
        val schemeIndex = raw.indexOf("://")
        val hostPartStart = if (schemeIndex >= 0) schemeIndex + 3 else 0
        val match = EMBEDDED_PORT.find(raw.substring(hostPartStart)) ?: return raw to null
        val port = match.groupValues[1]
        val portInt = port.toIntOrNull() ?: return raw to null
        if (portInt !in 1..65535) return raw to null
        val absoluteStart = hostPartStart + match.range.first
        val absoluteEnd = hostPartStart + match.range.last + 1
        return raw.removeRange(absoluteStart, absoluteEnd) to port
    }

    /**
     * Composes the effective probe/connect URL from the host and port fields.
     * The port field wins; an invalid or empty port leaves the host input untouched.
     */
    fun composeServerUrl(hostInput: String, portInput: String): String {
        val raw = hostInput.trim()
        if (raw.isEmpty()) return raw
        val port = portInput.trim().toIntOrNull()
        if (port == null || port !in 1..65535) return raw
        val parsed = runCatching { HermesAddress.parse(raw) }.getOrNull() ?: return raw
        return parsed.newBuilder().port(port).build().toString()
    }
}
