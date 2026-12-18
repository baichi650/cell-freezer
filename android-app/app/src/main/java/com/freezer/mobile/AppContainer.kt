package com.freezer.mobile

import android.content.Context
import com.freezer.mobile.core.SecureStore
import com.freezer.mobile.data.api.FreezerApi
import com.freezer.mobile.data.db.FreezerDb
import com.freezer.mobile.data.prefs.SettingsStore
import com.freezer.mobile.data.repo.AccountRepository
import com.freezer.mobile.data.repo.AuthRepository
import com.freezer.mobile.data.repo.AuthState
import com.freezer.mobile.data.repo.CatalogRepository
import com.freezer.mobile.data.repo.CreateRepository
import com.freezer.mobile.data.repo.WriteRepository
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * Hand-written dependency container: one instance per process, created by
 * [FreezerApp]. No Hilt, no annotation processing beyond Room/KSP.
 */
class AppContainer(context: Context) {

    /**
     * Handler attached to every view-model coroutine.
     *
     * View-model scopes have no supervisor, so an uncaught throw inside one reaches
     * the thread's default handler and kills the process. A malformed payload or a
     * transient I/O error must degrade to a message, not a crash.
     */
    val crashGuard = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("FreezerApp", "Unhandled coroutine failure", throwable)
    }

    fun appContextGuard(): kotlinx.coroutines.CoroutineExceptionHandler = crashGuard

    private val appContext = context.applicationContext

    /**
     * Tolerant but not sloppy: unknown server fields are ignored, absent ones take
     * their DTO default. `explicitNulls = false` keeps `before`/`after` out of the
     * log JSON when they are null, which the server reads as "empty".
     */
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    /** Container-scoped so the 401 callback never leaks a fresh MainScope per call. */
    private val scope =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)

    val secureStore: SecureStore = SecureStore()

    val settings: SettingsStore = SettingsStore(appContext, secureStore)

    val api: FreezerApi = FreezerApi(json)

    val auth: AuthRepository = AuthRepository(api, settings)

    /**
     * Dynamic-label translation (folder / box / sample names) via the SERVER's ONNX model.
     *
     * One instance for the process: its cache is what keeps a scrolling list from paying for the
     * same folder name repeatedly, so a per-screen instance would throw that away.
     */
    val translations: com.freezer.mobile.data.repo.TranslationRepository =
        com.freezer.mobile.data.repo.TranslationRepository(api)

    /**
     * Account self-service + admin console.
     *
     * Has no database dependency on purpose: password changes and user administration must
     * work even when the cache cannot be opened.
     */
    val account: AccountRepository = AccountRepository(api = api, settings = settings, auth = auth)

    /**
     * The database name depends on server + account, so it is opened lazily once
     * the signed-in account is known.
     */
    @Volatile
    private var database: FreezerDb? = null

    @Volatile
    private var dbKey: String = ""

    @Synchronized
    fun openDatabase(host: String, username: String): FreezerDb {
        val key = "$host\u0000$username"
        val existing = database
        if (existing != null && key == dbKey) return existing
        existing?.close()
        val opened = FreezerDb.build(appContext, host, username)
        database = opened
        dbKey = key
        catalogRef = null
        writeRef = null
        return opened
    }

    fun databaseOrNull(): FreezerDb? = database

    @Volatile
    private var catalogRef: CatalogRepository? = null

    @Volatile
    private var writeRef: WriteRepository? = null
    private var createRef: CreateRepository? = null

    /**
     * Opens the per-account database and proves it is actually usable.
     *
     * Cold start must call this: a stored token means [AuthRepository.restore] goes
     * straight to Home without passing through LoginViewModel, and every Home /
     * Search / Settings view model asks for [catalog] or [writer] immediately. Before
     * this existed, restoring a session crashed on `error("Database not opened yet")`.
     *
     * Returns false when the file cannot be opened. `Room.databaseBuilder().build()`
     * is lazy - it does not touch SQLite - so a bare `build()` would report success
     * even for a corrupt or unwritable database and the failure would surface later
     * inside a `viewModelScope.launch`, where nothing catches it. The read below
     * forces the real open.
     */
    @Synchronized
    fun ensureDatabase(session: AuthState): Boolean {
        val existing = database
        if (existing != null && catalogRef != null) return true
        val opened = runCatching { openDatabase(session.serverAddress, session.username) }
            .getOrElse { return false }
        // Force the SQLite handle: this is where a corrupt file / no space shows up.
        return runCatching { opened.openHelper.readableDatabase }.isSuccess
    }

    @Synchronized
    fun catalog(): CatalogRepository {
        val db = database ?: error("Database not opened yet - call ensureDatabase() first")
        catalogRef?.let { return it }
        return CatalogRepository(db, api, settings, json).also { catalogRef = it }
    }

    /**
     * Creates folders and containers.
     *
     * Needs the catalog only for its `json` free read path; the create itself always
     * re-fetches bootstrap so the submitted list is current.
     */
    @Synchronized
    fun creator(): CreateRepository {
        createRef?.let { return it }
        return CreateRepository(api = api, catalog = catalog(), json = json).also { createRef = it }
    }

    @Synchronized
    fun writer(): WriteRepository {        val db = database ?: error("Database not opened yet - call ensureDatabase() first")
        writeRef?.let { return it }
        return WriteRepository(
            db = db,
            api = api,
            catalog = catalog(),
            json = json,
            // A 401 on a log append means the session died between the commit and
            // the log call: drop the token and tell the UI to return to login.
            onUnauthorizedCallback = {
                scope.launch {
                    auth.onUnauthorized()
                    signalSessionExpired()
                }
            },
        ).also { writeRef = it }
    }

    /**
     * Set when any request comes back 401.
     *
     * The UI observes this and navigates to Login. Clearing the token alone is not
     * enough: nothing else in the app reads token state, so before this existed a
     * stale session left every screen retrying a 401 forever.
     */
    private val _sessionExpired = kotlinx.coroutines.flow.MutableStateFlow(false)
    val sessionExpired: kotlinx.coroutines.flow.StateFlow<Boolean> = _sessionExpired

    fun acknowledgeSessionExpired() {
        _sessionExpired.value = false
    }

    fun signalSessionExpired() {
        _sessionExpired.value = true
    }

    @Synchronized
    fun resetRepositories() {
        catalogRef = null
        writeRef = null
    }
}
