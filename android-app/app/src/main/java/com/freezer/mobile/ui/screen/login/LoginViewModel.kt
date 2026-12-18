package com.freezer.mobile.ui.screen.login

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.data.repo.AuthState
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LoginUiState(
    /**
     * Scheme half, chosen with a picker instead of being typed.
     *
     * The two halves are stored SEPARATELY, not as one string that gets re-parsed. Storing the
     * joined text and splitting it back for the field broke pasting: while `input text` types
     * `http://` character by character, the intermediate `http:` was written back as the host,
     * so the field ended up containing the residue of its own normalisation.
     */
    val scheme: String = ServerAddress.schemes.first(),
    /** `host:port` half - the only part with a text field, and exactly what the user typed. */
    val host: String = "",
    val username: String = "",
    val password: String = "",
    val busy: Boolean = false,
    val testing: Boolean = false,
    val connectionMessage: String? = null,
    val connectionOk: Boolean? = null,
    val error: String? = null,
) {
    /** Full address used for requests, e.g. `http://192.168.1.50:8362`. Derived, never stored. */
    val serverAddress: String get() = ServerAddress.join(scheme, host)

    /** Plain http is allowed for lab LANs but must be called out (§2.3). */
    val isCleartext: Boolean get() = scheme == "http://"
    val canSubmit: Boolean
        get() = host.isNotBlank() && username.isNotBlank() && password.isNotEmpty() && !busy
}

class LoginViewModel(container: AppContainer) : BaseViewModel(container) {

    private val _state = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    private val _signedIn = MutableStateFlow(false)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

    init {
        viewModelScope.launch(guard) {
            val snapshot = container.settings.snapshot()
            // A stored address may predate the picker, so it is SPLIT once here and then kept
            // as two fields. After this, nothing re-parses: the field only ever holds what the
            // user typed.
            val (scheme, host) = ServerAddress.split(snapshot.serverAddress)
            _state.update {
                it.copy(
                    scheme = scheme,
                    host = host,
                    username = snapshot.username,
                )
            }
        }
    }

    /**
     * Edits only the HOST half; the scheme comes from the picker.
     *
     * A pasted scheme is lifted off here (`http://10.0.0.7:9000` in the box while the picker
     * says https becomes scheme=https, host=10.0.0.7:9000). Everything else is kept verbatim,
     * including a half-typed `http:` - rewriting the field mid-keystroke is what made pasting
     * fail before.
     */
    fun onHostChanged(value: String) {
        val current = _state.value
        val pasted = ServerAddress.schemes.firstOrNull {
            value.startsWith(it, ignoreCase = true)
        }
        val scheme = pasted ?: current.scheme
        val host = ServerAddress.sanitizeHost(
            if (pasted != null) value.removePrefixPrefix(pasted) else value,
        )
        _state.update { it.copy(scheme = scheme.lowercase(), host = host, error = null) }
    }

    fun onSchemeChanged(scheme: String) {
        _state.update { it.copy(scheme = scheme, error = null) }
    }

    /** `String.removePrefix` that also accepts a case-insensitive match. */
    private fun String.removePrefixPrefix(prefix: String): String =
        if (regionMatches(0, prefix, 0, prefix.length, ignoreCase = true)) {
            substring(prefix.length)
        } else {
            this
        }

    fun onUsernameChanged(value: String) = _state.update { it.copy(username = value, error = null) }

    fun onPasswordChanged(value: String) = _state.update { it.copy(password = value, error = null) }

    /** `GET /api/health`, no auth required. */
    fun testConnection() {
        val current = _state.value
        if (current.serverAddress.isBlank() || current.testing) return
        _state.update { it.copy(testing = true, connectionMessage = null, connectionOk = null) }
        viewModelScope.launch(guard) {
            when (val result = container.auth.testConnection(current.serverAddress)) {
                is ApiResult.Ok -> _state.update {
                    it.copy(testing = false, connectionOk = true, connectionMessage = result.data)
                }

                is ApiResult.Err -> _state.update {
                    it.copy(testing = false, connectionOk = false, connectionMessage = result.message)
                }
            }
        }
    }

    fun submit() {
        val current = _state.value
        if (!current.canSubmit) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch(guard) {
            when (val result = container.auth.login(current.serverAddress, current.username, current.password)) {
                is ApiResult.Ok -> {
                    openSession(result.data)
                    _state.update { it.copy(busy = false, password = "") }
                    _signedIn.value = true
                }

                is ApiResult.Err -> _state.update { it.copy(busy = false, error = result.message) }
            }
        }
    }

    /** The database is per server+account, so it is opened right after login. */
    private suspend fun openSession(state: AuthState) {
        container.resetRepositories()
        // build() touches the filesystem; keep it off the main thread.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            container.openDatabase(state.serverAddress, state.username)
        }
    }
}
