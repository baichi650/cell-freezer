package com.freezer.mobile.ui.screen.login

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Server address assembly.
 *
 * The point of the split is that the user never types `://` or a slash: the scheme is a picker
 * and the field holds `host:port`. These tests lock the round trip, because a mismatch here
 * would silently produce an unusable address (`http://http://host` is the classic failure when
 * a paste lands in the host box).
 */
class ServerAddressTest {

    @Test
    fun `split lifts the scheme off`() {
        assertEquals("http://" to "192.168.1.50:8362", ServerAddress.split("http://192.168.1.50:8362"))
        assertEquals("https://" to "a.example:8443", ServerAddress.split("https://a.example:8443"))
    }

    @Test
    fun `split keeps a bare host usable`() {
        // Stored data may predate the picker (or come from a paste with no scheme).
        assertEquals("http://" to "10.0.0.5:8362", ServerAddress.split("10.0.0.5:8362"))
        assertEquals("http://" to "", ServerAddress.split(""))
    }

    @Test
    fun `split drops a trailing slash so the field never shows one`() {
        assertEquals("http://" to "host:1", ServerAddress.split("http://host:1/"))
    }

    @Test
    fun `join is the inverse of split`() {
        val raw = "https://10.1.2.3:9000"
        val (scheme, host) = ServerAddress.split(raw)
        assertEquals(raw, ServerAddress.join(scheme, host))
    }

    @Test
    fun `join strips a scheme pasted into the host box`() {
        // The user copies "http://192.168.1.50:8362" from a chat and drops it in; without this
        // the result would be "https://http://192.168.1.50:8362".
        assertEquals("https://192.168.1.50:8362", ServerAddress.join("https://", "http://192.168.1.50:8362"))
        assertEquals("http://192.168.1.50:8362", ServerAddress.join("http://", "http://192.168.1.50:8362"))
    }

    @Test
    fun `join strips leading slashes and whitespace`() {
        assertEquals("http://host:1", ServerAddress.join("http://", "  /host:1  "))
        assertEquals("http://host:1", ServerAddress.join("http://", "/host:1/"))
    }

    @Test
    fun `a pasted scheme never survives as a broken host`() {
        // Regression: sanitizing BEFORE stripping the scheme turned
        // "http://10.0.0.7:9000" into "http:10.0.0.7:9000", which then matched no scheme
        // prefix and was stored as a host - an address the app cannot parse.
        assertEquals("https://10.0.0.7:9000", ServerAddress.join("https://", "http://10.0.0.7:9000"))
        assertEquals("https://10.0.0.7:9000", ServerAddress.join("https://", "http://10.0.0.7:9000/"))
        assertEquals("10.0.0.7:9000", ServerAddress.split(ServerAddress.join("https://", "http://10.0.0.7:9000")).second)
    }

    @Test
    fun `an empty host joins to nothing`() {
        // "" must stay "" (not "http://"), or the login button would look enabled with no
        // server at all.
        assertEquals("", ServerAddress.join("http://", ""))
        assertEquals("", ServerAddress.join("http://", "   "))
    }

    @Test
    fun `switching the scheme keeps the host`() {
        val host = ServerAddress.split("http://192.168.1.50:8362").second
        assertEquals("https://192.168.1.50:8362", ServerAddress.join("https://", host))
    }

    @Test
    fun `sanitizeHost only strips whitespace while typing`() {
        assertEquals("192.168.1.50:8362", ServerAddress.sanitizeHost("192.168.1.50:8362"))
        assertEquals("192.168.1.50:8362", ServerAddress.sanitizeHost("192.168 .1.8:8362"))
        // Slashes are KEPT here: removing them per keystroke would destroy a pasted
        // "http://host" before join() can recognise the scheme. join() removes them after.
        assertEquals("http://host:1", ServerAddress.sanitizeHost("http://host:1"))
    }

    @Test
    fun `every offered scheme survives a round trip`() {
        ServerAddress.schemes.forEach { scheme ->
            val joined = ServerAddress.join(scheme, "host:1234")
            assertEquals(scheme, ServerAddress.split(joined).first)
            assertEquals("host:1234", ServerAddress.split(joined).second)
        }
        // http must be the default: the lab server has no certificate.
        assertEquals("http://", ServerAddress.schemes.first())
        assertTrue(ServerAddress.schemes.size >= 2)
    }
}
