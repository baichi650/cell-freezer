package com.freezer.mobile.ui.screen.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 权限设置 alignment with the desktop client.
 *
 * The web client's `PERMISSION_GROUPS` / `PERMISSION_LABELS` are the reference: same six
 * groups, same titles in the same order, same fifteen keys, and none of the two legacy
 * visibility keys (the desktop does not show them either - the server does not even define
 * them any more; `userCanMakePrivateFolder` / `userCanMakePrivateBox` replaced them).
 */
class PermissionGroupsTest {

    private val desktopGroups = listOf(
        "容器权限" to listOf(
            "userCanCreateBox", "userCanRenameBox", "userCanMoveBox", "userCanDeleteBox",
        ),
        "容器改私密（独立开关）" to listOf("userCanMakePrivateBox"),
        "文件夹权限" to listOf(
            "userCanCreateFolder", "userCanRenameFolder", "userCanMoveFolder", "userCanDeleteFolder",
        ),
        "文件夹改私密（独立开关）" to listOf("userCanMakePrivateFolder"),
        "数据与日志" to listOf(
            "userCanImportData", "userCanExportData", "userCanManageLogs", "userCanViewAllLogs",
        ),
        "系统" to listOf("userCanManageBackup"),
    )

    @Test
    fun `groups and titles match the desktop client`() {
        assertEquals(desktopGroups, PERMISSION_GROUPS.map { it.title to it.keys })
    }

    @Test
    fun `the table has exactly the fifteen server keys, without duplicates`() {
        val keys = PERMISSION_GROUPS.flatMap { it.keys }
        assertEquals(15, keys.size)
        assertEquals(keys.size, keys.toSet().size)
        // The server's DEFAULT_PERMISSIONS, verbatim.
        assertEquals(keys.toSet(), PERMISSION_LABELS.keys)
    }

    @Test
    fun `every rendered key has a Chinese label`() {
        PERMISSION_GROUPS.flatMap { it.keys }.forEach { key ->
            assertTrue("missing label for $key", PERMISSION_LABELS[key]?.isNotBlank() == true)
        }
    }

    @Test
    fun `legacy visibility keys are never rendered`() {
        // If an old server still returns them they must not appear as switches NOR as
        // "unknown" rows: the desktop client offers no such toggle.
        val state = AdminPermissionsUiState(
            permissions = mapOf(
                "userCanChangeFolderVisibility" to true,
                "userCanChangeBoxVisibility" to false,
                "userCanCreateBox" to true,
            ),
        )
        // Only the two legacy keys are unknown here, and both are filtered out; the real key
        // is in a group, so nothing is left for the "其他" section.
        assertEquals(emptyList<String>(), state.unknownKeys)
        assertTrue(LEGACY_HIDDEN_PERMISSIONS.containsAll(
            listOf("userCanChangeFolderVisibility", "userCanChangeBoxVisibility"),
        ))
        PERMISSION_GROUPS.flatMap { it.keys }.forEach { key ->
            assertTrue("$key must not be inside a group", key !in LEGACY_HIDDEN_PERMISSIONS)
        }
    }
}
