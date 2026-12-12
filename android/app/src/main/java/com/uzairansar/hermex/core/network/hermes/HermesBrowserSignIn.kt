package com.uzairansar.hermex.core.network.hermes

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Loopback PKCE (S256) browser sign-in flow matching iOS `HermesBrowserSignIn.swift`.
 *
 * Binds an ephemeral `127.0.0.1:<port>` TCP socket, opens the host's `/auth/native/authorize`
 * endpoint in the system browser / Custom Tab, receives `/callback?code=...&state=...`,
 * validates `state`, and returns `(code, codeVerifier)` for `/auth/native/token` exchange.
 */
class HermesBrowserSignIn(
    private val timeoutMillis: Long = 180_000L,
) {
    data class AuthorizationCode(
        val code: String,
        val codeVerifier: String,
        val redirectUri: String,
    )

    data class PkceParameters(
        val verifier: String,
        val challenge: String,
        val state: String,
    )

    suspend fun authorize(
        baseUrl: HttpUrl,
        openBrowser: suspend (authorizeUrl: String) -> Unit,
    ): AuthorizationCode = withContext(Dispatchers.IO) {
        val pkce = generatePkce()
        val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        try {
            val port = serverSocket.localPort
            val redirectUri = "http://127.0.0.1:$port/callback"
            val authorizeUrl = HermesAddress.resolveUrl(
                baseUrl = baseUrl,
                relativePath = "/auth/native/authorize",
                queryParameters = mapOf(
                    "code_challenge" to pkce.challenge,
                    "code_challenge_method" to "S256",
                    "redirect_uri" to redirectUri,
                    "state" to pkce.state,
                ),
            ).toString()

            val resultDeferred = CompletableDeferred<String>()
            val acceptThread = Thread {
                try {
                    while (!resultDeferred.isCompleted && !serverSocket.isClosed) {
                        val socket = serverSocket.accept()
                        socket.use { client ->
                            client.soTimeout = 5_000
                            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                            val requestLine = reader.readLine().orEmpty()
                            val pathAndQuery = requestLine.split(' ').getOrNull(1).orEmpty()
                            val params = parseQueryParams(pathAndQuery)
                            val error = params["error"]
                            val code = params["code"]
                            val returnedState = params["state"]

                            val htmlResponse = when {
                                error != null -> {
                                    resultDeferred.completeExceptionally(
                                        HermesFailure.BrowserSignInFailed("Browser sign-in failed: $error"),
                                    )
                                    buildCallbackResponse("Sign-in failed. You can close this tab and return to Hermex.")
                                }
                                code.isNullOrBlank() || returnedState != pkce.state -> {
                                    buildCallbackResponse("Waiting for valid sign-in callback…")
                                }
                                else -> {
                                    resultDeferred.complete(code)
                                    buildCallbackResponse("Signed in! You can close this tab and return to Hermex.")
                                }
                            }
                            client.getOutputStream().write(htmlResponse.toByteArray(Charsets.UTF_8))
                            client.getOutputStream().flush()
                        }
                    }
                } catch (error: Throwable) {
                    if (!resultDeferred.isCompleted) {
                        resultDeferred.completeExceptionally(error)
                    }
                }
            }.apply {
                isDaemon = true
                name = "hermes-pkce-callback"
                start()
            }

            openBrowser(authorizeUrl)

            val code = withTimeout(timeoutMillis) {
                resultDeferred.await()
            }
            acceptThread.interrupt()
            AuthorizationCode(
                code = code,
                codeVerifier = pkce.verifier,
                redirectUri = redirectUri,
            )
        } finally {
            runCatching { serverSocket.close() }
        }
    }

    private fun buildCallbackResponse(message: String): String {
        val body = "<!doctype html><html><body style='font-family:system-ui;padding:24px;text-align:center'><h3>$message</h3></body></html>"
        return buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n")
            append("Connection: close\r\n\r\n")
            append(body)
        }
    }

    companion object {
        fun generatePkce(random: SecureRandom = SecureRandom()): PkceParameters {
            val verifierBytes = ByteArray(32).also(random::nextBytes)
            val stateBytes = ByteArray(16).also(random::nextBytes)
            val encoder = Base64.getUrlEncoder().withoutPadding()
            val verifier = encoder.encodeToString(verifierBytes)
            val state = encoder.encodeToString(stateBytes)
            val challengeBytes = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            val challenge = encoder.encodeToString(challengeBytes)
            return PkceParameters(verifier = verifier, challenge = challenge, state = state)
        }

        internal fun parseQueryParams(pathAndQuery: String): Map<String, String> {
            val query = pathAndQuery.substringAfter('?', missingDelimiterValue = "")
            if (query.isEmpty()) return emptyMap()
            return query.split('&')
                .mapNotNull { pair ->
                    if (pair.isEmpty()) return@mapNotNull null
                    val idx = pair.indexOf('=')
                    val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
                    val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
                    val key = URLDecoder.decode(rawKey, Charsets.UTF_8.name())
                    val value = URLDecoder.decode(rawVal, Charsets.UTF_8.name())
                    key to value
                }
                .toMap()
        }
    }
}
