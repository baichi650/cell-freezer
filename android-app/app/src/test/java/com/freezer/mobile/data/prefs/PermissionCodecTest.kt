package com.freezer.mobile.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Permissions are the only thing standing between a normal user and an admin-only row, so
 * both halves are pinned: the persisted codec must round-trip, and the gating rule must match
 * the server's `_check_permission` (admin bypasses everything).
 */
class PermissionCodecTest {

    @Test
    fun `round trip preserves every key and value`() {
        val source = mapOf(
            "userCanCreateBox" to true,
            "userCanDeleteFolder" to false,
            "userCanManageBackup" to true,
            "userCanViewAllLogs" to false,
        )
        assertEquals(source, PermissionCodec.decode(PermissionCodec.encode(source)))
    }

    @Test
    fun `empty map and empty string both decode to no grants`() {
        assertEquals(emptyMap<String, Boolean>(), PermissionCodec.decode(PermissionCodec.encode(emptyMap())))
        assertEquals(emptyMap<String, Boolean>(), PermissionCodec.decode(""))
        assertEquals(emptyMap<String, Boolean>(), PermissionCodec.decode("{}"))
    }

    @Test
    fun `malformed stored values degrade to no grants instead of throwing`() {
        for (raw in listOf("not json", "{", "[]", "{oops}", "{a:}", "{a:maybe}", "null")) {
            assertEquals("raw=$raw", emptyMap<String, Boolean>(), PermissionCodec.decode(raw))
        }
    }

    @Test
    fun `non boolean values are never read as a grant`() {
        // The server rejects string grants for the same reason: "false" must not be truthy.
        assertEquals(emptyMap<String, Boolean>(), PermissionCodec.decode("{\"userCanDeleteBox\":\"yes\"}"))
        assertEquals(mapOf("a" to false), PermissionCodec.decode("{\"a\":false}"))
    }

    @Test
    fun `encode drops blank keys`() {
        val encoded = PermissionCodec.encode(mapOf("" to true, "k" to false))
        assertEquals(mapOf("k" to false), PermissionCodec.decode(encoded))
    }

    // ---------------------------------------------------------------- gating

    @Test
    fun `admin bypasses every permission exactly like the server`() {
        val admin = SettingsSnapshot(role = "admin", permissions = emptyMap())
        assertTrue(admin.isAdmin)
        assertTrue(admin.can("userCanManageBackup"))
        assertTrue(admin.can("userCanDeleteFolder"))
        assertTrue(admin.can("anythingAtAll"))
    }

    @Test
    fun `a normal user only gets what was granted`() {
        val user = SettingsSnapshot(
            role = "user",
            permissions = mapOf("userCanCreateBox" to true, "userCanDeleteFolder" to false),
        )
        assertFalse(user.isAdmin)
        assertTrue(user.can("userCanCreateBox"))
        assertFalse(user.can("userCanDeleteFolder"))
        // Absent key = not granted, never an implicit true.
        assertFalse(user.can("userCanManageBackup"))
    }

    @Test
    fun `role comparison ignores case and padding`() {
        assertTrue(SettingsSnapshot(role = " ADMIN ").isAdmin)
        assertTrue(SettingsSnapshot(role = "Admin").can("userCanManageBackup"))
        assertFalse(SettingsSnapshot(role = "administrator").isAdmin)
        assertFalse(SettingsSnapshot(role = "").isAdmin)
    }
}
