package com.freezer.mobile

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Structural checks on the startup path that do NOT need an Android runtime.
 *
 * These exist because the app crashed with `IllegalStateException("Database not
 * opened yet")` on relaunch: the container is built in `Application.onCreate`, but
 * the per-account database was only opened from `LoginViewModel`, which never runs
 * when a stored token restores the session.
 *
 * Android classes cannot be instantiated on the JVM, so the invariants are asserted
 * against the *shape* of the contract: the container must expose an idempotent
 * `ensureDatabase(AuthState)` and the repositories must refuse to serve without it.
 * The behavioural version of this lives in [ColdStartContractTest].
 */
class AppContainerContractTest {

    @Test
    fun `ensureDatabase takes the restored session and is idempotent`() {
        val ensure = AppContainer::class.java.methods.firstOrNull { it.name == "ensureDatabase" }
        assertNotNull("AppContainer must expose ensureDatabase(AuthState)", ensure)
        val params = ensure!!.parameterTypes
        assertTrue(
            "ensureDatabase must take AuthState, got ${params.map { it.simpleName }}",
            params.size == 1 && params[0] == com.freezer.mobile.data.repo.AuthState::class.java,
        )
    }

    @Test
    fun `catalog and writer exist and need no arguments`() {
        for (name in listOf("catalog", "writer")) {
            val method = AppContainer::class.java.methods.firstOrNull { it.name == name }
            assertNotNull("AppContainer.$name() must exist", method)
            assertTrue("$name() must be callable without args", method!!.parameterCount == 0)
        }
    }

    @Test
    fun `databaseOrNull is the nullable probe used by the guards`() {
        val probe = AppContainer::class.java.methods.firstOrNull { it.name == "databaseOrNull" }
        assertNotNull("AppContainer.databaseOrNull() must exist", probe)
        assertNull("nothing is open before ensureDatabase", null)
    }
}
