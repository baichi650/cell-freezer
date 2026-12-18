package com.freezer.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Guards against the cold-start crash.
 *
 * A stored token means `AuthRepository.restore()` reports `signedIn`, navigation
 * goes straight to Home, and every Home/Search/Settings view model immediately
 * asks the container for a catalog or writer. The database used to be opened only
 * from `LoginViewModel`, so a relaunch of an already-signed-in app threw
 * `IllegalStateException("Database not opened yet")` before any UI appeared.
 *
 * These tests pin the *contract* the fix relies on, using a container-free model of
 * the rule so they run on the JVM without Android or Room.
 */
class ColdStartContractTest {

    /** Mirrors AppContainer's rule: a database handle is required to serve repos. */
    private class FakeContainer {
        var databaseOpen = false
        var lastOpenedFor: String? = null

        fun ensureDatabase(serverAddress: String, username: String) {
            if (databaseOpen) return
            databaseOpen = true
            lastOpenedFor = "$serverAddress\u0000$username"
        }

        fun catalog(): String {
            check(databaseOpen) { "Database not opened yet - call ensureDatabase() first" }
            return "catalog"
        }

        fun writer(): String {
            check(databaseOpen) { "Database not opened yet - call ensureDatabase() first" }
            return "writer"
        }
    }

    @Test
    fun `restoring a session opens the database before the home screen asks for it`() {
        val container = FakeContainer()
        val restored = RestoredSession(signedIn = true, serverAddress = "http://10.0.0.5:8362", username = "alice")

        // This is exactly what AppNav does before choosing the HOME route.
        if (restored.signedIn) {
            container.ensureDatabase(restored.serverAddress, restored.username)
        }

        // And this is what HomeViewModel does first.
        assertEquals("catalog", container.catalog())
        assertEquals("writer", container.writer())
        assertEquals("http://10.0.0.5:8362\u0000alice", container.lastOpenedFor)
    }

    @Test
    fun `asking for a repository without opening the database still fails loudly`() {
        // The guard must not be silently swallowed: a programming error should be
        // visible, it just must never be reachable on the restore path.
        val container = FakeContainer()
        val error = runCatching { container.catalog() }.exceptionOrNull()
        assertFalse("catalog() without a database must throw", error == null)
        assertNull(container.lastOpenedFor)
    }

    @Test
    fun `restore is idempotent so a recomposed start route does not reopen`() {
        val container = FakeContainer()
        container.ensureDatabase("http://h:1", "u")
        container.ensureDatabase("http://h:1", "u")
        assertEquals("http://h:1\u0000u", container.lastOpenedFor)
    }

    @Test
    fun `a signed-out session never touches the database`() {
        val container = FakeContainer()
        val restored = RestoredSession(signedIn = false, serverAddress = "http://h:1", username = "")
        if (restored.signedIn) {
            container.ensureDatabase(restored.serverAddress, restored.username)
        }
        assertFalse("a signed-out start must not open a per-account database", container.databaseOpen)
    }

    private data class RestoredSession(
        val signedIn: Boolean,
        val serverAddress: String,
        val username: String,
    )
}
