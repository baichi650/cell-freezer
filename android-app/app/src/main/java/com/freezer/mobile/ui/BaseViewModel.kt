package com.freezer.mobile.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch


/** Shared plumbing: expose screen state and turn a `401` into a forced logout. */
abstract class BaseViewModel(protected val container: AppContainer) : ViewModel() {

    /** Set when any call returns 401; the host navigates to login. */
    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpired: StateFlow<Boolean> = _sessionExpired.asStateFlow()

    /** Non-blocking message shown in a snackbar. */
    /** Attached to every view-model coroutine so a stray throw cannot kill the app. */
    protected val guard: kotlinx.coroutines.CoroutineExceptionHandler =
        (container.appContextGuard())
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun showMessage(text: String) {
        _message.value = text
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun acknowledgeSessionExpired() {
        _sessionExpired.value = false
    }

    /**
     * Central `401` handling: clear the token, request the login screen, and keep
     * whatever the user had typed (drafts are stored separately).
     *
     * The container-level signal is what the navigator watches; the local flow is
     * kept for screens that want to react inline.
     */
    protected fun handleUnauthorized() {
        viewModelScope.launch(guard) {
            container.auth.onUnauthorized()
            _sessionExpired.value = true
            container.signalSessionExpired()
        }
    }

    protected fun <T> onError(result: ApiResult.Err) {
        if (result.kind == ErrorKind.UNAUTHORIZED || result.status == 401) {
            handleUnauthorized()
        }
        _message.value = result.message
    }
}
