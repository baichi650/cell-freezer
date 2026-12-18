package com.freezer.mobile.ui.screen.settings

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.data.api.BackupConfigDto
import com.freezer.mobile.data.api.BackupEntryDto
import com.freezer.mobile.data.api.QuarkConfigDto
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Backup management for the phone.
 *
 * SCOPE: creates / lists / deletes server-side backups, and drives the parts of the Quark
 * drive that are pure server configuration (on/off, remote folder, verify, upload one file).
 *
 * WHAT IS DELIBERATELY ABSENT: logging in to Quark. The cookie comes from a browser
 * automation job on the host, the server never returns it, and this client has no code path
 * that could hold one - so "sign in to Quark from the phone" is not a missing feature here,
 * it is a boundary.
 */
data class BackupUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val config: BackupConfigDto? = null,
    val backups: List<BackupEntryDto> = emptyList(),
    val running: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    /** Set when the account lacks admin rights; the whole card is then read-only. */
    val forbidden: Boolean = false,
    /** Name of the backup the user is about to delete (drives the confirm dialog). */
    val pendingDelete: String? = null,
    /** Quark panel: null until the first successful load. */
    val quark: QuarkConfigDto? = null,
    /** False when the server has no `quark_drive` module - the panel then explains why. */
    val quarkAvailable: Boolean = true,
    /** Name of the backup currently being uploaded to Quark, "" when idle. */
    val uploadingToQuark: String = "",
    /** Per-file upload outcome, keyed by file name, so a row can show its own result. */
    val quarkResults: Map<String, String> = emptyMap(),
) {
    val enabled: Boolean get() = config?.enabled == true
}

class BackupViewModel(container: AppContainer) : BaseViewModel(container) {

    private val _state = MutableStateFlow(BackupUiState())
    val state: StateFlow<BackupUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    /** Loads settings and the file list together: both are needed to render the card. */
    fun refresh(showSpinner: Boolean = false) {
        viewModelScope.launch(guard) {
            _state.update { it.copy(refreshing = showSpinner, loading = it.config == null) }
            val configResult = container.api.backupConfig()
            if (configResult is ApiResult.Err && configResult.kind == ErrorKind.FORBIDDEN) {
                _state.update {
                    it.copy(loading = false, refreshing = false, forbidden = true,
                        error = "需要管理员权限才能管理备份")
                }
                return@launch
            }

            val listResult = container.api.backupList()
            // Quark is loaded in the same pass: the panel is part of the same screen, and a
            // separate round trip would make it pop in after the rest of the card.
            val quarkResult = container.api.quarkConfig()
            _state.update { current ->
                val quarkOk = quarkResult as? ApiResult.Ok
                current.copy(
                    loading = false,
                    refreshing = false,
                    config = (configResult as? ApiResult.Ok)?.data?.config ?: current.config,
                    backups = (listResult as? ApiResult.Ok)?.data?.backups ?: current.backups,
                    quark = quarkOk?.data?.config ?: current.quark,
                    quarkAvailable = quarkOk?.data?.available ?: current.quarkAvailable,
                    // A failed background refresh must NOT overwrite a success message with
                    // a transport error: the backup itself already succeeded, and showing
                    // "unexpected end of stream" next to it reads as "the backup failed".
                    error = when {
                        configResult is ApiResult.Err && current.message == null ->
                            configResult.message
                        listResult is ApiResult.Err && current.message == null ->
                            listResult.message
                        else -> current.error
                    },
                )
            }
        }
    }

    /** Runs a backup now. */
    fun runNow() {
        if (_state.value.running || _state.value.busy) return
        _state.update { it.copy(running = true, error = null, message = null) }
        viewModelScope.launch(guard) {
            when (val result = container.api.runBackup()) {
                is ApiResult.Ok -> {
                    _state.update {
                        it.copy(
                            running = false,
                            error = null,
                            message = if (result.data.ok) {
                                "备份已创建：${result.data.filename.ifBlank { "完成" }}"
                            } else {
                                result.data.message
                            },
                        )
                    }
                    // The new file has to appear in the list. `refresh` keeps the success
                    // message intact even if this follow-up request fails.
                    refresh()
                }

                is ApiResult.Err -> _state.update {
                    it.copy(
                        running = false,
                        error = when (result.kind) {
                            ErrorKind.FORBIDDEN -> "需要管理员权限"
                            else -> result.message
                        },
                    )
                }
            }
        }
    }

    /** Asked by the UI before deleting; the dialog reads this value. */
    fun askDelete(name: String) = _state.update { it.copy(pendingDelete = name) }

    fun cancelDelete() = _state.update { it.copy(pendingDelete = null) }

    fun confirmDelete() {
        val name = _state.value.pendingDelete ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, pendingDelete = null, error = null, message = null) }
        viewModelScope.launch(guard) {
            when (val result = container.api.deleteBackup(name)) {
                is ApiResult.Ok -> {
                    _state.update {
                        it.copy(
                            busy = false,
                            message = if (result.data.ok) "已删除 $name" else result.data.message,
                        )
                    }
                    refresh()
                }

                is ApiResult.Err -> _state.update {
                    it.copy(busy = false, error = result.message)
                }
            }
        }
    }

    /** Enables/disables the automatic schedule. */
    fun setEnabled(enabled: Boolean) {
        val cfg = _state.value.config ?: return
        saveConfig(enabled = enabled, intervalHours = cfg.intervalHours, retention = cfg.retentionCount)
    }

    /** Changes how many backups are kept. */
    fun setRetention(count: Int) {
        val cfg = _state.value.config ?: return
        saveConfig(enabled = cfg.enabled, intervalHours = cfg.intervalHours, retention = count)
    }

    /** Changes the automatic interval in hours. */
    fun setInterval(hours: Int) {
        val cfg = _state.value.config ?: return
        saveConfig(enabled = cfg.enabled, intervalHours = hours, retention = cfg.retentionCount)
    }

    private fun saveConfig(enabled: Boolean, intervalHours: Int, retention: Int) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, message = null) }
        viewModelScope.launch(guard) {
            val body = buildJsonObject {
                put("enabled", enabled)
                put("intervalHours", intervalHours)
                put("retentionCount", retention)
            }.toString()
            when (val result = container.api.saveBackupConfig(body)) {
                is ApiResult.Ok -> _state.update {
                    it.copy(
                        busy = false,
                        config = result.data.config ?: it.config,
                        message = if (result.data.ok) "设置已保存" else result.data.message,
                    )
                }

                is ApiResult.Err -> _state.update { it.copy(busy = false, error = result.message) }
            }
        }
    }

    fun clearNotices() = _state.update { it.copy(message = null, error = null) }

    // ---------------------------------------------------------------- Quark drive

    /** Switches auto-upload on/off. Never touches the cookie. */
    fun setQuarkEnabled(enabled: Boolean) = saveQuark(enabled = enabled)

    /** Switches "upload after every scheduled backup" on/off. */
    fun setQuarkAutoUpload(auto: Boolean) = saveQuark(autoUpload = auto)

    /** Sets the remote folder the backups are uploaded into. */
    fun setQuarkRootDir(dir: String) = saveQuark(rootDir = dir)

    private fun saveQuark(
        enabled: Boolean? = null,
        autoUpload: Boolean? = null,
        rootDir: String? = null,
    ) {
        val cfg = _state.value.quark ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, message = null) }
        viewModelScope.launch(guard) {
            val body = buildJsonObject {
                put("enabled", enabled ?: cfg.enabled)
                put("autoUpload", autoUpload ?: cfg.autoUpload)
                put("rootDir", rootDir ?: cfg.rootDir)
            }.toString()
            when (val result = container.api.saveQuarkConfig(body)) {
                is ApiResult.Ok -> _state.update {
                    it.copy(
                        busy = false,
                        quark = result.data.config ?: it.quark,
                        message = if (result.data.ok) "网盘设置已保存" else result.data.message,
                    )
                }

                is ApiResult.Err -> _state.update {
                    it.copy(busy = false, error = result.message)
                }
            }
        }
    }

    /**
     * Asks the SERVER to verify the cookie it already holds.
     *
     * Failure is expected and meaningful (expired cookie => `needsRelogin`), so the message is
     * surfaced rather than treated as a transport error.
     */
    fun probeQuark() {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, message = null) }
        viewModelScope.launch(guard) {
            when (val result = container.api.probeQuark()) {
                is ApiResult.Ok -> _state.update {
                    it.copy(
                        busy = false,
                        quark = result.data.config ?: it.quark,
                        message = "连接正常",
                    )
                }

                is ApiResult.Err -> _state.update {
                    it.copy(busy = false, error = result.message)
                }
            }
        }
    }

    /** Uploads ONE backup file to the configured Quark folder. */
    fun uploadToQuark(name: String) {
        if (_state.value.uploadingToQuark.isNotEmpty()) return
        _state.update {
            it.copy(
                uploadingToQuark = name,
                quarkResults = it.quarkResults - name,
                error = null,
                message = null,
            )
        }
        viewModelScope.launch(guard) {
            when (val result = container.api.uploadBackupToQuark(name)) {
                is ApiResult.Ok -> _state.update {
                    val text = if (result.data.ok) {
                        "已上传到网盘"
                    } else {
                        result.data.message.ifBlank { "上传失败" }
                    }
                    it.copy(
                        uploadingToQuark = "",
                        quarkResults = it.quarkResults + (name to text),
                        message = if (result.data.ok) "已上传 $name" else null,
                        error = if (result.data.ok) it.error else text,
                    )
                }

                is ApiResult.Err -> _state.update {
                    it.copy(
                        uploadingToQuark = "",
                        quarkResults = it.quarkResults + (name to result.message),
                        error = result.message,
                    )
                }
            }
        }
    }

    /** Human-readable size; the server reports bytes. */
    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = listOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "$bytes B" else String.format("%.1f %s", value, units[unit])
    }
}
