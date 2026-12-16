package com.uzairansar.hermex.core.network

import com.uzairansar.hermex.data.secure.SecretStore
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression: Direct Hermes sign-in cookies live in the connection's ephemeral jar.
 * The REST client must be able to share that jar, otherwise gateway REST calls arrive
 * cookie-less, 401, and log the user out when opening a conversation.
 */
class HermesApiClientCookieJarTest {
    @Test
    fun cookieJarOverrideCarriesSignInCookiesOnSubsequentRequests() = runBlocking {
        val server = MockWebServer()
        try {
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Set-Cookie", "hermes_session_at=token123; Path=/; HttpOnly")
                    .body("""{"status":"ok"}""")
                    .build(),
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"auth_enabled":true,"password_auth_enabled":true}""")
                    .build(),
            )
            val jar = PersistentCookieJar(InMemoryStore())
            val client = HermesApiClient(server.url("/"), OkHttpClient(), cookieJarOverride = jar)

            client.health()
            client.authStatus()

            val first = server.takeRequest()
            val second = server.takeRequest()
            assertNull(first.headers["Cookie"])
            assertEquals("hermes_session_at=token123", second.headers["Cookie"])
        } finally {
            server.close()
        }
    }

    @Test
    fun withoutOverrideTheBaseClientJarIsUsed() = runBlocking {
        val server = MockWebServer()
        try {
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"status":"ok"}""")
                    .build(),
            )
            val baseJar = PersistentCookieJar(InMemoryStore())
            val base = OkHttpClient.Builder().cookieJar(baseJar).build()
            val client = HermesApiClient(server.url("/"), base)

            client.health()

            assertEquals(1, server.requestCount)
        } finally {
            server.close()
        }
    }

    private class InMemoryStore : SecretStore {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
        override fun clearPrefix(prefix: String) {
            values.keys.filter { it.startsWith(prefix) }.forEach(values::remove)
        }
        override fun update(transform: (Map<String, String>) -> Map<String, String>) {
            val updated = transform(values.toMap())
            values.clear()
            values.putAll(updated)
        }
    }
}
