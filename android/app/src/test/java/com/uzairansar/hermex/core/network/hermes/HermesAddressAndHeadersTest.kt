package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.network.CustomHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesAddressAndHeadersTest {
    @Test
    fun parsesSchemelessLocalAndTailscaleAsHttpAndPublicAsHttps() {
        assertEquals("http://localhost:9119/", HermesAddress.parse("localhost:9119").toString())
        assertEquals("http://mybox.local:9119/", HermesAddress.parse("mybox.local:9119").toString())
        assertEquals("http://hermesbox/", HermesAddress.parse("hermesbox").toString())
        assertEquals("http://100.64.1.20:9119/", HermesAddress.parse("100.64.1.20:9119").toString())
        assertEquals("http://192.168.1.10:9119/", HermesAddress.parse("192.168.1.10:9119").toString())
        assertEquals("https://hermes.example.com/", HermesAddress.parse("hermes.example.com").toString())
    }

    @Test
    fun rewritesWebSocketSchemesAndExtractsSubpathPrefix() {
        val wsParsed = HermesAddress.parse("wss://example.com/Hermes/chat/session-123")
        assertEquals("https://example.com/Hermes", wsParsed.toString())
        assertTrue(HermesAddress.hasSubpathPrefix(wsParsed))
        assertEquals("/Hermes", HermesAddress.pathPrefix(wsParsed))
        assertEquals("https://example.com/Hermes", HermesAddress.canonicalServerId(wsParsed))

        val apiUrl = HermesAddress.resolveUrl(wsParsed, "/api/status", mapOf("profile" to "default"))
        assertEquals("https://example.com/Hermes/api/status?profile=default", apiUrl.toString())

        val wsUrl = HermesAddress.resolveWebSocketUrl(wsParsed, "/api/ws", mapOf("profile" to "work"))
        assertEquals("wss://example.com/Hermes/api/ws?profile=work", wsUrl)
    }

    @Test
    fun rootCanonicalServerIdKeepsTrailingSlashForWebuiCompatibility() {
        val root = HermesAddress.parse("https://hermes.tailnet.ts.net/login")
        assertFalse(HermesAddress.hasSubpathPrefix(root))
        assertEquals("https://hermes.tailnet.ts.net/", HermesAddress.canonicalServerId(root))
    }

    @Test
    fun rejectsEmbeddedCredentialsAndUnsafePaths() {
        assertThrows(IllegalArgumentException::class.java) {
            HermesAddress.parse("https://user:pass@example.com")
        }
        assertThrows(IllegalArgumentException::class.java) {
            HermesAddress.parse("https://example.com/hermes//double")
        }
        assertThrows(IllegalArgumentException::class.java) {
            HermesAddress.parse("ftp://example.com")
        }
    }

    @Test
    fun headerValidationBlocksForbiddenAndBearerHeaders() {
        val valid = HermesHeaders.validate(
            listOf(
                CustomHeader("CF-Access-Client-Id", "abc"),
                CustomHeader("CF-Access-Client-Secret", "xyz"),
            ),
        )
        assertEquals(2, valid.size)

        assertThrows(IllegalArgumentException::class.java) {
            HermesHeaders.validate(listOf(CustomHeader("X-Hermes-Session-Token", "secret")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HermesHeaders.validate(listOf(CustomHeader("Sec-WebSocket-Protocol", "foo")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HermesHeaders.validate(listOf(CustomHeader("Authorization", "Bearer tok")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HermesHeaders.validate(listOf(CustomHeader("Authorization", "Basic abc")), forBrowserSignIn = true)
        }
    }

    @Test
    fun compatibilitySemVerGatesWorkAsExpected() {
        assertTrue(HermesCompatibility.supportsMinimum("1.0.0"))
        assertTrue(HermesCompatibility.supportsMinimum("0.21.3"))
        assertFalse(HermesCompatibility.supportsMinimum("0.21.2"))
        assertTrue(HermesCompatibility.supportsTitlePreview("0.21.6"))
        assertFalse(HermesCompatibility.supportsTitlePreview("0.21.5"))
    }
}
