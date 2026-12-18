package com.freezer.mobile.ui.screen.settings

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.data.prefs.SafeAreaOffset
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * State for the personalisation screen only.
 *
 * SCOPE: identity, password, sign-out and backup all moved to the account screen, so this view
 * model no longer owns a session or a sync queue. Keeping those actions here would have meant
 * two places able to log the user out.
 */
data class SettingsUiState(
    val username: String = "",
    val displayName: String = "",
    val serverAddress: String = "",
    val role: String = "",
    val readOnlyMode: Boolean = false,
    /** null = follow the system setting. */
    val reduceTransparency: Boolean? = null,
    /** "system" / "light" / "dark". */
    val themeMode: String = "system",
    /** Extra vertical content padding in dp (0 = compact). */
    val contentPadding: Int = 0,
    /** Display language for dynamic labels: "system" / "zh" / "en". */
    val language: String = "system",
    /** User compensation added on top of the system safe-area insets. */
    val safeAreaOffset: SafeAreaOffset = SafeAreaOffset(),
)

class SettingsViewModel(container: AppContainer) : BaseViewModel(container) {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        reload()
    }

    private fun reload() {
        viewModelScope.launch(guard) {
            val snapshot = container.settings.snapshot()
            _state.update {
                it.copy(
                    username = snapshot.username,
                    displayName = snapshot.displayName,
                    serverAddress = snapshot.serverAddress,
                    role = snapshot.role,
                    readOnlyMode = snapshot.readOnlyMode,
                    reduceTransparency = snapshot.reduceTransparency,
                    themeMode = container.settings.themeMode.first(),
                    contentPadding = container.settings.contentPadding.first(),
                    language = container.settings.language.first(),
                    safeAreaOffset = snapshot.safeAreaOffset,
                )
            }
        }
    }

    fun setReadOnlyMode(enabled: Boolean) {
        viewModelScope.launch(guard) {
            container.auth.setReadOnlyMode(enabled)
            _state.update { it.copy(readOnlyMode = enabled) }
        }
    }

    fun setReduceTransparency(value: Boolean?) {
        viewModelScope.launch(guard) {
            container.auth.setReduceTransparency(value)
            _state.update { it.copy(reduceTransparency = value) }
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch(guard) {
            container.auth.setThemeMode(mode)
            _state.update { it.copy(themeMode = mode) }
        }
    }

    /** Persists the dynamic-label language and mirrors it into the screen state. */
    fun setLanguage(value: String) {
        viewModelScope.launch(guard) {
            container.settings.saveLanguage(value)
            _state.update { it.copy(language = value) }
        }
    }
    /** Extra vertical breathing room around screen content. Clamped 0..32dp. */
    fun setContentPadding(dp: Int) {
        viewModelScope.launch(guard) {
            container.settings.saveContentPadding(dp)
            _state.update { it.copy(contentPadding = dp.coerceIn(0, 32)) }
        }
    }

    /**
     * Safe-area compensation, written as a whole because the four sides live together.
     *
     * Every write is clamped by `SafeAreaOffset.clamped()`, so a slider that overshoots can
     * never persist an out-of-range value; the state is updated from the CLAMPED copy so the
     * UI and the store cannot disagree.
     */
    fun setSafeArea(type: SafeAreaSide, dp: Int) {
        val current = _state.value.safeAreaOffset
        val next = when (type) {
            SafeAreaSide.TOP -> current.copy(top = dp)
            SafeAreaSide.BOTTOM -> current.copy(bottom = dp)
            SafeAreaSide.START -> current.copy(start = dp)
            SafeAreaSide.END -> current.copy(end = dp)
        }.clamped()
        viewModelScope.launch(guard) {
            container.settings.saveSafeAreaOffset(next)
            _state.update { it.copy(safeAreaOffset = next) }
        }
    }

    /** 恢复系统默认: back to a pure system inset, i.e. every offset 0. */
    fun resetSafeArea() {
        viewModelScope.launch(guard) {
            container.settings.clearSafeAreaOffset()
            _state.update { it.copy(safeAreaOffset = SafeAreaOffset()) }
        }
    }
}

/** Which side of the safe area a slider belongs to. */
enum class SafeAreaSide { TOP, BOTTOM, START, END }
