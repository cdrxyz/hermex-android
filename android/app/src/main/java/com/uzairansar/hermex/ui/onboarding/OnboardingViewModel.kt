package com.uzairansar.hermex.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.uzairansar.hermex.ui.SavedStatePolicy
import com.uzairansar.hermex.ui.setBoundedString
import com.uzairansar.hermex.core.runSuspendCatching
import com.uzairansar.hermex.core.network.hermes.HermesAuthMode
import com.uzairansar.hermex.core.network.hermes.HermesSignInMethod
import com.uzairansar.hermex.core.network.hermes.ServerKind
import com.uzairansar.hermex.core.network.parseCustomHeaderLines
import com.uzairansar.hermex.data.repository.AuthRepository
import com.uzairansar.hermex.data.repository.AuthState
import com.uzairansar.hermex.data.repository.ServerProbeResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class OnboardingUiState(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val customHeadersText: String = "",
    val isBusy: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
    val isPasswordRequired: Boolean = true,
    val isConnected: Boolean = false,
    val detectedServerKind: ServerKind? = null,
    val detectedServerLabel: String? = null,
    val offersBrowserSignIn: Boolean = false,
    val isOpenHermesHost: Boolean = false,
)

class OnboardingViewModel(
    private val authRepository: AuthRepository,
    private val savedStateHandle: SavedStateHandle? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<OnboardingUiState> = _state

    fun updateServerUrl(value: String) = _state.update {
        val boundedValue = SavedStatePolicy.boundedInput(value)
        savedStateHandle?.setBoundedString(SAVED_SERVER_URL, boundedValue)
        it.copy(
            serverUrl = boundedValue,
            message = null,
            messageIsError = false,
            isPasswordRequired = true,
            detectedServerKind = null,
            detectedServerLabel = null,
            offersBrowserSignIn = false,
            isOpenHermesHost = false,
        )
    }

    fun updateUsername(value: String) = _state.update {
        it.copy(username = value, message = null, messageIsError = false)
    }

    fun updatePassword(value: String) = _state.update {
        it.copy(password = value, message = null, messageIsError = false)
    }

    fun updateCustomHeadersText(value: String) = _state.update {
        it.copy(customHeadersText = value, message = null, messageIsError = false)
    }

    fun testConnection() {
        val snapshot = _state.value
        val headers = parseHeadersOrShowMessage(snapshot.customHeadersText) ?: return
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, message = null, messageIsError = false) }
            runSuspendCatching { authRepository.probeServer(snapshot.serverUrl, headers) }
                .onSuccess { result ->
                    when (result) {
                        is ServerProbeResult.DirectHermes -> {
                            val topo = result.topology
                            val offersPkce = HermesSignInMethod.BROWSER_PKCE in topo.offeredSignInMethods
                            val offersPassword = HermesSignInMethod.PASSWORD in topo.offeredSignInMethods
                            val openHost = !topo.authRequired
                            val label = when {
                                topo.servesWebapp -> "Hermes Webapp"
                                topo.relaysSessions -> "Hermes 1.0 Host"
                                else -> "Hermes Host"
                            } + (topo.version?.let { " ($it)" }.orEmpty())
                            _state.update {
                                it.copy(
                                    isBusy = false,
                                    detectedServerKind = ServerKind.HERMES,
                                    detectedServerLabel = label,
                                    offersBrowserSignIn = offersPkce,
                                    isOpenHermesHost = openHost,
                                    isPasswordRequired = topo.authRequired && offersPassword,
                                    message = when {
                                        openHost -> "Hermes host detected. No password required — anyone who can reach this address can use your agent."
                                        offersPkce && !offersPassword -> "Hermes host detected. Sign in with your browser."
                                        offersPkce -> "Hermes host detected. Sign in with password or browser."
                                        else -> "Hermes host detected. Password required."
                                    },
                                    messageIsError = false,
                                )
                            }
                        }

                        is ServerProbeResult.LegacyWebUi -> {
                            val status = result.authStatus
                            val passkeyOnly = status.authEnabled == true && status.passwordAuthEnabled == false
                            _state.update {
                                it.copy(
                                    isBusy = false,
                                    detectedServerKind = ServerKind.WEBUI,
                                    detectedServerLabel = "Hermes WebUI (Legacy)",
                                    offersBrowserSignIn = false,
                                    isOpenHermesHost = false,
                                    message = if (passkeyOnly) {
                                        "This server signs in with passkeys, which Hermex doesn't support yet."
                                    } else if (status.authEnabled == true) {
                                        "Connection ok. Password required."
                                    } else {
                                        "Connection ok. Password not required."
                                    },
                                    messageIsError = passkeyOnly,
                                    isPasswordRequired = status.authEnabled != false && status.passwordAuthEnabled != false,
                                )
                            }
                        }
                    }
                }
                .onFailure { error ->
                    _state.update {
                        it.copy(
                            isBusy = false,
                            message = error.message ?: "Connection failed.",
                            messageIsError = true,
                        )
                    }
                }
        }
    }

    fun connect() {
        val snapshot = _state.value
        val headers = parseHeadersOrShowMessage(snapshot.customHeadersText) ?: return
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, message = null, messageIsError = false) }
            runSuspendCatching {
                authRepository.configure(
                    serverUrlString = snapshot.serverUrl,
                    password = snapshot.password,
                    customHeaders = headers,
                    username = snapshot.username,
                )
            }
                .onSuccess {
                    _state.update { it.copy(isBusy = false, isConnected = true) }
                }
                .onFailure { error ->
                    val message = error.message ?: "Sign in failed."
                    _state.update {
                        it.copy(
                            isBusy = false,
                            message = message,
                            messageIsError = true,
                            isPasswordRequired = it.isPasswordRequired ||
                                message.contains("password", ignoreCase = true),
                        )
                    }
                }
        }
    }

    fun signInWithBrowser(openBrowser: suspend (authorizeUrl: String) -> Unit) {
        val snapshot = _state.value
        val headers = parseHeadersOrShowMessage(snapshot.customHeadersText) ?: return
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, message = null, messageIsError = false) }
            runSuspendCatching {
                authRepository.configureDirectHermes(
                    serverUrlString = snapshot.serverUrl,
                    authMode = HermesAuthMode.BROWSER_PKCE,
                    customHeaders = headers,
                    openBrowserForPkce = openBrowser,
                )
            }
                .onSuccess {
                    _state.update { it.copy(isBusy = false, isConnected = true) }
                }
                .onFailure { error ->
                    _state.update {
                        it.copy(
                            isBusy = false,
                            message = error.message ?: "Browser sign-in failed.",
                            messageIsError = true,
                        )
                    }
                }
        }
    }

    private fun parseHeadersOrShowMessage(text: String) =
        runCatching { parseCustomHeaderLines(text) }
            .onFailure {
                _state.update {
                    it.copy(
                        message = "Could not parse custom headers.",
                        messageIsError = true,
                    )
                }
            }
            .getOrNull()

    private fun initialState(): OnboardingUiState {
        val authState = authRepository.state.value
        val savedServer = (authState as? AuthState.LoggedOut)?.server?.toString().orEmpty()
        val activeServerId = authRepository.servers.value.activeServerId
        val savedHeaders = activeServerId
            ?.let(authRepository::customHeaders)
            .orEmpty()
            .joinToString("\n") { header -> "${header.name}: ${header.value}" }
        return OnboardingUiState(
            serverUrl = SavedStatePolicy.boundedInput(
                savedStateHandle?.get<String>(SAVED_SERVER_URL) ?: savedServer,
            ),
            customHeadersText = savedHeaders,
        )
    }

    private companion object {
        const val SAVED_SERVER_URL = "onboarding_server_url"
    }
}
