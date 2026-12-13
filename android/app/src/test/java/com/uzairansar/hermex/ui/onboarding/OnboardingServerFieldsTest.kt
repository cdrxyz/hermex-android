package com.uzairansar.hermex.ui.onboarding

import com.uzairansar.hermex.core.network.hermes.ServerKind
import org.junit.Assert.assertEquals
import org.junit.Test

class OnboardingServerFieldsTest {
    @Test
    fun defaultPortsFollowServerKind() {
        assertEquals(9119, OnboardingServerFields.defaultPort(ServerKind.HERMES))
        assertEquals(8787, OnboardingServerFields.defaultPort(ServerKind.WEBUI))
        assertEquals("9119", OnboardingServerFields.defaultPortString(ServerKind.HERMES))
        assertEquals("8787", OnboardingServerFields.defaultPortString(ServerKind.WEBUI))
    }

    @Test
    fun extractEmbeddedPortSplitsExplicitPorts() {
        assertEquals(
            "http://192.168.1.50/" to "9119",
            OnboardingServerFields.extractEmbeddedPort("http://192.168.1.50:9119/"),
        )
        assertEquals(
            "https://server.tailnet-name.ts.net" to "8787",
            OnboardingServerFields.extractEmbeddedPort("https://server.tailnet-name.ts.net:8787"),
        )
        assertEquals(
            "192.168.1.50" to "9119",
            OnboardingServerFields.extractEmbeddedPort("192.168.1.50:9119"),
        )
        assertEquals(
            "http://host/chat" to "8787",
            OnboardingServerFields.extractEmbeddedPort("http://host:8787/chat"),
        )
        assertEquals(
            "[::1]" to "9119",
            OnboardingServerFields.extractEmbeddedPort("[::1]:9119"),
        )
    }

    @Test
    fun extractEmbeddedPortLeavesPortlessAndInvalidInputAlone() {
        assertEquals(
            "https://server.tailnet-name.ts.net" to null,
            OnboardingServerFields.extractEmbeddedPort("https://server.tailnet-name.ts.net"),
        )
        assertEquals(
            "http://host:0/" to null,
            OnboardingServerFields.extractEmbeddedPort("http://host:0/"),
        )
        assertEquals(
            "http://host:99999/" to null,
            OnboardingServerFields.extractEmbeddedPort("http://host:99999/"),
        )
        assertEquals("" to null, OnboardingServerFields.extractEmbeddedPort(""))
    }

    @Test
    fun composeServerUrlAppliesThePortField() {
        assertEquals(
            "http://192.168.1.50:9119/",
            OnboardingServerFields.composeServerUrl("192.168.1.50", "9119"),
        )
        assertEquals(
            "https://server.tailnet-name.ts.net:8787/",
            OnboardingServerFields.composeServerUrl("https://server.tailnet-name.ts.net", "8787"),
        )
        assertEquals(
            "http://192.168.1.50:9999/",
            OnboardingServerFields.composeServerUrl("192.168.1.50:1234", "9999"),
        )
    }

    @Test
    fun composeServerUrlKeepsRawInputWhenPortInvalid() {
        assertEquals("192.168.1.50", OnboardingServerFields.composeServerUrl("192.168.1.50", ""))
        assertEquals("host", OnboardingServerFields.composeServerUrl("host", "abc"))
        assertEquals("", OnboardingServerFields.composeServerUrl("", "9119"))
    }
}
