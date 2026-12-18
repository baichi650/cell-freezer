package com.freezer.mobile.data.api

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the account / admin DTOs.
 *
 * These pin the exact wire shapes read out of `deploy-package/freezer_app.py`:
 *  - `list_users()` -> username / displayName / role / disabled / hasPassword
 *  - `update_user()` accepts ONLY role / displayName / disabled
 *  - `/api/admin/permissions` is a flat `{key: bool}` map
 *
 * The request-body tests matter as much as the response ones: sending an extra key to
 * `update_user` is harmless, but sending `permissions` (which the server does not read) would
 * make a per-user permission UI look like it worked when nothing was saved.
 */
class AdminModelsTest {

    /** Same configuration as AppContainer.json. */
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    @Test
    fun `admin user list decodes the fields list_users actually returns`() {
        val body = """
            {"ok":true,"users":[
              {"username":"alice","displayName":"Alice","disabled":false,"role":"admin","hasPassword":true},
              {"username":"bob","displayName":"","disabled":true,"role":"user","hasPassword":false,
               "someFutureField":1}
            ]}
        """.trimIndent()
        val decoded = json.decodeFromString(AdminUsersResponse.serializer(), body)
        assertTrue(decoded.ok)
        assertEquals(2, decoded.users.size)
        val alice = decoded.users[0]
        assertEquals("alice", alice.username)
        assertEquals("Alice", alice.displayName)
        assertEquals("admin", alice.role)
        assertFalse(alice.disabled)
        assertTrue(alice.hasPassword)
        val bob = decoded.users[1]
        assertTrue(bob.disabled)
        assertFalse(bob.hasPassword)
    }

    @Test
    fun `update user body only carries the fields the server reads`() {
        // Role-only update: displayName/disabled are null and explicitNulls=false drops them,
        // so update_user sees exactly one key and leaves the rest untouched.
        val encoded = json.encodeToString(UpdateUserBody.serializer(), UpdateUserBody(role = "admin"))
        assertTrue(encoded.contains("\"role\":\"admin\""))
        assertFalse("displayName must be omitted, not sent as null", encoded.contains("displayName"))
        assertFalse("disabled must be omitted, not sent as null", encoded.contains("disabled"))
    }

    @Test
    fun `update user body can disable an account`() {
        val encoded = json.encodeToString(UpdateUserBody.serializer(), UpdateUserBody(disabled = true))
        assertTrue(encoded.contains("\"disabled\":true"))
        assertFalse(encoded.contains("\"role\""))
    }

    @Test
    fun `change password body uses the server's camelCase keys`() {
        val encoded = json.encodeToString(
            ChangePasswordBody.serializer(),
            ChangePasswordBody(oldPassword = "old", newPassword = "new"),
        )
        assertTrue(encoded.contains("\"oldPassword\":\"old\""))
        assertTrue(encoded.contains("\"newPassword\":\"new\""))
    }

    @Test
    fun `reset password body is keyed newPassword`() {
        val encoded = json.encodeToString(ResetPasswordBody.serializer(), ResetPasswordBody(newPassword = "s3cret"))
        assertEquals("""{"newPassword":"s3cret"}""", encoded)
    }

    @Test
    fun `create user body matches create_user's positional arguments`() {
        val encoded = json.encodeToString(
            CreateUserBody.serializer(),
            CreateUserBody(username = "carol", password = "pass", displayName = "Carol", role = "user"),
        )
        assertTrue(encoded.contains("\"username\":\"carol\""))
        assertTrue(encoded.contains("\"password\":\"pass\""))
        assertTrue(encoded.contains("\"displayName\":\"Carol\""))
        assertTrue(encoded.contains("\"role\":\"user\""))
    }

    @Test
    fun `permissions response decodes the flat boolean map`() {
        val body = """
            {"ok":true,"permissions":{
              "userCanCreateBox":true,"userCanDeleteFolder":false,
              "userCanManageBackup":false,"userCanViewAllLogs":true}}
        """.trimIndent()
        val decoded = json.decodeFromString(PermissionsResponse.serializer(), body)
        assertTrue(decoded.ok)
        assertEquals(4, decoded.permissions.size)
        assertEquals(true, decoded.permissions["userCanCreateBox"])
        assertEquals(false, decoded.permissions["userCanManageBackup"])
    }

    @Test
    fun `simple ok response surfaces the server message and reason`() {
        val body = """{"ok":false,"message":"Old password is incorrect"}"""
        val decoded = json.decodeFromString(SimpleOkResponse.serializer(), body)
        assertFalse(decoded.ok)
        assertEquals("Old password is incorrect", decoded.message)
    }

    @Test
    fun `forbidden admin reply still decodes`() {
        // 403 body: parsed by FreezerApi.parseError, but the shape must round-trip here too.
        val body = """{"ok":false,"message":"Admin access required"}"""
        val decoded = json.decodeFromString(SimpleOkResponse.serializer(), body)
        assertFalse(decoded.ok)
        assertEquals("Admin access required", decoded.message)
    }
}
