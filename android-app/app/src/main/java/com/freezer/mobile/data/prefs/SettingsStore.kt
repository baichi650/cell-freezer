package com.freezer.mobile.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.freezer.mobile.core.SecureStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore by preferencesDataStore(name = "freezer_settings")

/**
 * Local settings: server address in clear text (so it stays editable), bearer
 * token encrypted through AndroidKeystore before it reaches DataStore.
 */
class SettingsStore(
    private val context: Context,
    private val secureStore: SecureStore,
) {
    private val store = context.settingsDataStore

    val serverAddress: Flow<String> = store.data.map { it[KEY_SERVER] ?: "" }
    val username: Flow<String> = store.data.map { it[KEY_USERNAME] ?: "" }
    val displayName: Flow<String> = store.data.map { it[KEY_DISPLAY_NAME] ?: "" }
    val readOnlyMode: Flow<Boolean> = store.data.map { it[KEY_READ_ONLY] ?: false }
    /**
     * Appearance: "system" (default), "light" or "dark".
     *
     * Stored as a string rather than a boolean so "follow system" stays distinct
     * from an explicit choice - a boolean cannot express the third state.
     */
    val themeMode: Flow<String> = store.data.map { it[KEY_THEME_MODE] ?: THEME_SYSTEM }
    /**
     * Display language: "system" (default), "zh" or "en".
     *
     * Three states for the same reason the theme has three: "follow the phone" must stay
     * distinct from an explicit choice, and a boolean cannot express that.
     */
    val language: Flow<String> = store.data.map { it[KEY_LANGUAGE] ?: LANG_SYSTEM }
    /**
     * Extra vertical breathing room around screen content, in dp.
     *
     * 0 = compact (default). Range is clamped on write; the UI offers 0/8/16/24.
     */
    val contentPadding: Flow<Int> = store.data.map { it[KEY_CONTENT_PADDING] ?: 0 }
    /** null = follow the system setting. */
    val reduceTransparency: Flow<Boolean?> = store.data.map { prefs ->
        prefs[KEY_REDUCE_TRANSPARENCY]?.let { it == "on" }
    }
    val role: Flow<String> = store.data.map { it[KEY_ROLE] ?: "" }
    val lastManifestRevision: Flow<Int> = store.data.map { it[KEY_MANIFEST_REVISION] ?: 0 }
    val lastSyncAt: Flow<Long> = store.data.map { it[KEY_LAST_SYNC_AT] ?: 0L }
    /** `1-1`-keyed last submitted record, offered by "copy from last put". */
    val lastRecordJson: Flow<String> = store.data.map { it[KEY_LAST_RECORD] ?: "" }
    /** Cached bootstrap snapshot that rebuilds the fridge structure without a request. */
    val fridgeCacheJson: Flow<String> = store.data.map { it[KEY_FRIDGE_CACHE] ?: "" }

    /**
     * Safe-area compensation, in dp, applied ON TOP of the system insets.
     *
     * Not an override: the final inset is `system + offset`, so a phone with no notch keeps
     * behaving exactly as before at 0/0/0/0, and a phone whose notch the OEM under-reports can
     * be pushed in by a few dp. Negative values are not offered - shrinking a system inset can
     * put content under the cutout, which is worse than extra white space.
     */
    val safeAreaOffset: Flow<SafeAreaOffset> = store.data.map { prefs ->
        SafeAreaOffset(
            top = prefs[KEY_SAFE_TOP] ?: 0,
            bottom = prefs[KEY_SAFE_BOTTOM] ?: 0,
            start = prefs[KEY_SAFE_START] ?: 0,
            end = prefs[KEY_SAFE_END] ?: 0,
        )
    }

    suspend fun snapshot(): SettingsSnapshot = store.data.first().let { prefs ->
        SettingsSnapshot(
            serverAddress = prefs[KEY_SERVER] ?: "",
            username = prefs[KEY_USERNAME] ?: "",
            displayName = prefs[KEY_DISPLAY_NAME] ?: "",
            role = prefs[KEY_ROLE] ?: "",
            readOnlyMode = prefs[KEY_READ_ONLY] ?: false,
            reduceTransparency = prefs[KEY_REDUCE_TRANSPARENCY]?.let { it == "on" },
            contentPadding = prefs[KEY_CONTENT_PADDING] ?: 0,
            manifestRevision = prefs[KEY_MANIFEST_REVISION] ?: 0,
            lastSyncAt = prefs[KEY_LAST_SYNC_AT] ?: 0L,
            lastErrorAt = prefs[KEY_LAST_ERROR_AT] ?: 0L,
            permissions = PermissionCodec.decode(prefs[KEY_PERMISSIONS_JSON] ?: ""),
            fridgeCacheJson = prefs[KEY_FRIDGE_CACHE] ?: "",
            safeAreaOffset = SafeAreaOffset(
                top = prefs[KEY_SAFE_TOP] ?: 0,
                bottom = prefs[KEY_SAFE_BOTTOM] ?: 0,
                start = prefs[KEY_SAFE_START] ?: 0,
                end = prefs[KEY_SAFE_END] ?: 0,
            ),
        )
    }

    /** Reads back the decrypted bearer token, or "" when absent/undecryptable. */
    suspend fun token(): String {
        val packed = store.data.first()[KEY_TOKEN] ?: ""
        if (packed.isBlank()) return ""
        return runCatching { secureStore.decrypt(packed) }.getOrDefault("")
    }

    suspend fun saveServerAddress(address: String) {
        store.edit { it[KEY_SERVER] = address }
    }

    suspend fun saveSession(
        username: String,
        displayName: String,
        role: String,
        token: String,
    ) {
        store.edit { prefs ->
            prefs[KEY_USERNAME] = username
            prefs[KEY_DISPLAY_NAME] = displayName
            prefs[KEY_ROLE] = role
            prefs[KEY_TOKEN] = if (token.isBlank()) "" else secureStore.encrypt(token)
        }
    }

    suspend fun updateToken(token: String) {
        store.edit { prefs ->
            prefs[KEY_TOKEN] = if (token.isBlank()) "" else secureStore.encrypt(token)
        }
    }

    suspend fun saveReadOnlyMode(enabled: Boolean) {
        store.edit { it[KEY_READ_ONLY] = enabled }
    }

    suspend fun saveContentPadding(dp: Int) {
        val clamped = dp.coerceIn(0, 32)
        store.edit { it[KEY_CONTENT_PADDING] = clamped }
    }

    suspend fun saveThemeMode(mode: String) {
        val normalized = when (mode) {
            THEME_LIGHT, THEME_DARK -> mode
            else -> THEME_SYSTEM
        }
        store.edit { it[KEY_THEME_MODE] = normalized }
    }

    /** Persists the display language: "system", "zh" or "en". Anything else means "system". */
    suspend fun saveLanguage(language: String) {
        val normalized = when (language) {
            LANG_ZH, LANG_EN -> language
            else -> LANG_SYSTEM
        }
        store.edit { it[KEY_LANGUAGE] = normalized }
    }

    suspend fun saveReduceTransparency(value: Boolean?) {
        store.edit { prefs ->
            if (value == null) prefs.remove(KEY_REDUCE_TRANSPARENCY) else prefs[KEY_REDUCE_TRANSPARENCY] = if (value) "on" else "off"
        }
    }

    /**
     * Writes the safe-area compensation.
     *
     * Each side is clamped on write; the upper bounds match the UI's slider ranges so a stale
     * or hand-edited value can never push the layout most of the way off screen.
     */
    suspend fun saveSafeAreaOffset(offset: SafeAreaOffset) {
        val clamped = offset.clamped()
        store.edit { prefs ->
            prefs[KEY_SAFE_TOP] = clamped.top
            prefs[KEY_SAFE_BOTTOM] = clamped.bottom
            prefs[KEY_SAFE_START] = clamped.start
            prefs[KEY_SAFE_END] = clamped.end
        }
    }

    /** Clears the compensation, i.e. "恢复系统默认" (not "forget the setting"). */
    suspend fun clearSafeAreaOffset() {
        store.edit { prefs ->
            prefs.remove(KEY_SAFE_TOP)
            prefs.remove(KEY_SAFE_BOTTOM)
            prefs.remove(KEY_SAFE_START)
            prefs.remove(KEY_SAFE_END)
        }
    }

    suspend fun saveSyncState(manifestRevision: Int, syncedAt: Long) {
        store.edit { prefs ->
            prefs[KEY_MANIFEST_REVISION] = manifestRevision
            prefs[KEY_LAST_SYNC_AT] = syncedAt
        }
    }

    /**
     * Records the moment the last request failed, for the sync badge's red state.
     *
     * Kept SEPARATE from `lastSyncAt` on purpose: the badge must be able to say "the last
     * attempt failed 30 s ago" while still reporting when the last SUCCESS was.
     */
    suspend fun saveLastErrorAt(at: Long) {
        store.edit { it[KEY_LAST_ERROR_AT] = at }
    }

    /**
     * Persists the effective permission map.
     *
     * Stored as a JSON string rather than 17 typed keys: the server owns the key set
     * (DEFAULT_PERMISSIONS), so a new server-side switch must not require an app update
     * just to be readable.
     */
    suspend fun savePermissions(permissions: Map<String, Boolean>) {
        store.edit { it[KEY_PERMISSIONS_JSON] = PermissionCodec.encode(permissions) }
    }

    suspend fun saveLastRecord(json: String) {
        store.edit { it[KEY_LAST_RECORD] = json }
    }

    /**
     * Stores the bootstrap snapshot the fridge mapper needs (see FridgeCacheCodec).
     *
     * Written on every successful bootstrap: the layout is small and the newest one is always
     * the correct one, so there is no value in a "keep the largest" policy.
     */
    suspend fun saveFridgeCache(json: String) {
        store.edit { it[KEY_FRIDGE_CACHE] = json }
    }

    /** Clears the session but keeps the server address so the next login is short. */
    suspend fun clearSession() {
        store.edit { prefs ->
            prefs.remove(KEY_TOKEN)
            prefs.remove(KEY_USERNAME)
            prefs.remove(KEY_DISPLAY_NAME)
            prefs.remove(KEY_ROLE)
            prefs.remove(KEY_LAST_RECORD)
            // Grants belong to the account: keeping them would let the next user inherit
            // them until the first bootstrap lands.
            prefs.remove(KEY_PERMISSIONS_JSON)
            // A failure time is only meaningful for the session that recorded it; leaving it
            // would paint the very first frame of the next login red.
            prefs.remove(KEY_LAST_ERROR_AT)
            // The fridge layout is per-account too: another user must not inherit it.
            prefs.remove(KEY_FRIDGE_CACHE)
        }
    }

    suspend fun clearAll() {
        store.edit { it.clear() }
    }

    companion object {
        const val THEME_SYSTEM = "system"
        const val LANG_SYSTEM = "system"
        const val LANG_ZH = "zh"
        const val LANG_EN = "en"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"

        private val KEY_SERVER = stringPreferencesKey("server_address")
        private val KEY_USERNAME = stringPreferencesKey("username")
        private val KEY_DISPLAY_NAME = stringPreferencesKey("display_name")
        private val KEY_ROLE = stringPreferencesKey("role")
        private val KEY_TOKEN = stringPreferencesKey("token_cipher")
        private val KEY_READ_ONLY = booleanPreferencesKey("read_only_mode")
        private val KEY_REDUCE_TRANSPARENCY = stringPreferencesKey("reduce_transparency")
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_LANGUAGE = stringPreferencesKey("language")
        private val KEY_CONTENT_PADDING = intPreferencesKey("content_padding_dp")
        private val KEY_MANIFEST_REVISION = intPreferencesKey("manifest_revision")
        private val KEY_LAST_SYNC_AT = longPreferencesKey("last_sync_at")
        private val KEY_LAST_ERROR_AT = longPreferencesKey("last_error_at")
        private val KEY_PERMISSIONS_JSON = stringPreferencesKey("permissions_json")
        private val KEY_LAST_RECORD = stringPreferencesKey("last_record_json")
        private val KEY_FRIDGE_CACHE = stringPreferencesKey("fridge_cache_json")
        private val KEY_SAFE_TOP = intPreferencesKey("safe_area_top_dp")
        private val KEY_SAFE_BOTTOM = intPreferencesKey("safe_area_bottom_dp")
        private val KEY_SAFE_START = intPreferencesKey("safe_area_start_dp")
        private val KEY_SAFE_END = intPreferencesKey("safe_area_end_dp")

        /** Thin aliases so callers/tests can reach the codec without a Context. */
        fun encodePermissions(permissions: Map<String, Boolean>): String =
            PermissionCodec.encode(permissions)

        fun decodePermissions(raw: String): Map<String, Boolean> = PermissionCodec.decode(raw)
    }
}

data class SettingsSnapshot(
    val serverAddress: String = "",
    val username: String = "",
    val displayName: String = "",
    val role: String = "",
    val readOnlyMode: Boolean = false,
    val reduceTransparency: Boolean? = null,
    val contentPadding: Int = 0,
    val manifestRevision: Int = 0,
    val lastSyncAt: Long = 0L,
    /** When the last request failed; 0 = no failure recorded. Drives the red badge. */
    val lastErrorAt: Long = 0L,
    /** Effective grants as last reported by login or bootstrap (admin = all true). */
    val permissions: Map<String, Boolean> = emptyMap(),
    /** Serialized bootstrap snapshot for the fridge mapper; " = no cache yet. */
    val fridgeCacheJson: String = "",
    /** Extra safe-area padding on top of the system insets (see [SafeAreaOffset]). */
    val safeAreaOffset: SafeAreaOffset = SafeAreaOffset(),
) {
    val isAdmin: Boolean get() = role.trim().lowercase() == "admin"

    /**
     * Same rule as the server's `_check_permission`: an admin bypasses everything,
     * otherwise the stored grant decides. False for an unknown key.
     */
    fun can(permission: String): Boolean = isAdmin || permissions[permission] == true
}
