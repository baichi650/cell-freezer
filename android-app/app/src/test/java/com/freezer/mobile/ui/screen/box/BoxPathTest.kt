package com.freezer.mobile.ui.screen.box

import com.freezer.mobile.data.db.FolderEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The container header's breadcrumb.
 *
 * On this server a fridge is a ROOT FOLDER and its tiers/racks/drawers are nested child
 * folders, so walking `parentId` from a box's own `folderId` reproduces the reference path
 * (`-80 › 第四层(病毒 菌液库) › 病毒 菌液库 › 1B2`). These tests pin the three properties that
 * actually matter on a phone: the walk terminates, it never invents a name, and truncation
 * keeps the LEAF visible.
 */
class BoxPathTest {

    private fun folder(id: String, name: String, parentId: String? = null) =
        FolderEntity(
            id = id,
            name = name,
            nameEn = "",
            parentId = parentId,
            totalBoxes = 0,
            totalSamples = 0,
            totalCapacity = 0,
            visibility = "public",
            ownerUsername = "",
            sortOrder = 1,
            noAccess = false,
            updatedAt = 0L,
        )

    /** The real shape: -80 › 第四层(病毒 菌液库) › 病毒 菌液库 › 1B2 */
    private val tree = listOf(
        folder("f_80", "-80"),
        folder("f_tier4", "第四层(病毒 菌液库)", "f_80"),
        folder("f_drawer", "病毒 菌液库", "f_tier4"),
        folder("f_1b2", "1B2", "f_drawer"),
        folder("f_other", "其他", "f_80"),
    )

    // ------------------------------------------------------------ chain walking

    @Test
    fun `path is root to leaf`() {
        assertEquals(
            listOf("-80", "第四层(病毒 菌液库)", "病毒 菌液库", "1B2"),
            folderPathOf("f_1b2", tree),
        )
    }

    @Test
    fun `a root folder is a single segment`() {
        assertEquals(listOf("-80"), folderPathOf("f_80", tree))
    }

    @Test
    fun `a leaf with no children stops at itself`() {
        assertEquals(
            listOf("-80", "其他"),
            folderPathOf("f_other", tree),
        )
    }

    // ------------------------------------------------------------ degenerate input

    @Test
    fun `unknown folder id yields an empty path instead of throwing`() {
        assertEquals(emptyList<String>(), folderPathOf("nope", tree))
        assertEquals(emptyList<String>(), folderPathOf("", tree))
        assertEquals(emptyList<String>(), folderPathOf(null, tree))
        assertEquals(emptyList<String>(), folderPathOf("f_80", emptyList()))
    }

    @Test
    fun `a broken link keeps what was collected instead of fabricating a name`() {
        // `f_orphan` points at a parent that is NOT in the cache (e.g. a folder this user may
        // not see). The walk must stop, keep the truthful part, and add no placeholder.
        val orphan = listOf(folder("f_orphan", "孤儿抽屉", "f_missing"))
        assertEquals(listOf("孤儿抽屉"), folderPathOf("f_orphan", orphan))
        assertTrue(folderPathOf("f_orphan", orphan).none { it == "f_missing" })
    }

    @Test
    fun `a cycle terminates and does not duplicate segments`() {
        // A.parent = B, B.parent = A. Without a visited set this loop never ends.
        val cyclic = listOf(
            folder("a", "A", "b"),
            folder("b", "B", "a"),
        )
        val path = folderPathOf("a", cyclic)
        assertEquals(listOf("B", "A"), path)
        assertEquals("no segment may repeat", path.size, path.distinct().size)
    }

    @Test
    fun `a self referencing folder terminates`() {
        val selfLoop = listOf(folder("x", "自引用", "x"))
        assertEquals(listOf("自引用"), folderPathOf("x", selfLoop))
    }

    @Test
    fun `blank names are skipped rather than rendered as empty segments`() {
        val blank = listOf(
            folder("r", "-80"),
            folder("mid", "   ", "r"),
            folder("leaf", "1B2", "mid"),
        )
        assertEquals(listOf("-80", "1B2"), folderPathOf("leaf", blank))
    }

    // ------------------------------------------------------------ display text

    @Test
    fun `short paths are joined with the separator`() {
        assertEquals("1B2", breadcrumbText(listOf("1B2")))
        assertEquals("-80 › 其他 › 1B2", breadcrumbText(listOf("-80", "其他", "1B2")))
    }

    @Test
    fun `long paths drop the HEAD so the leaf stays visible`() {
        // The real four-segment path from the bug report: only the fridge name is dropped; the
        // tier, the drawer and the box's own folder survive, ending at the leaf `1B2`.
        val path = listOf("-80", "第四层(病毒 菌液库)", "病毒 菌液库", "1B2")
        assertEquals(
            "…" +
                BREADCRUMB_SEPARATOR + "第四层(病毒 菌液库)" +
                BREADCRUMB_SEPARATOR + "病毒 菌液库" +
                BREADCRUMB_SEPARATOR + "1B2",
            breadcrumbText(path),
        )
    }

    @Test
    fun `the leaf is always the last segment of a truncated path`() {
        val path = listOf("a", "b", "c", "d", "e", "leaf")
        val text = breadcrumbText(path)
        assertTrue("truncated text must end with the leaf: $text", text.endsWith("leaf"))
        assertTrue("truncated text must be marked as truncated", text.startsWith("…"))
        assertEquals("…" + BREADCRUMB_SEPARATOR + "d" + BREADCRUMB_SEPARATOR + "e" + BREADCRUMB_SEPARATOR + "leaf", text)
    }

    @Test
    fun `an empty path renders as an empty string so the header can omit the line`() {
        assertEquals("", breadcrumbText(emptyList()))
        assertEquals("", breadcrumbText(listOf("", "  ")))
    }

    @Test
    fun `segment limit is honoured exactly at the boundary`() {
        val three = listOf("x", "y", "z")
        assertEquals("x › y › z", breadcrumbText(three))
        // A fourth segment is what triggers truncation.
        assertEquals("… › y › z › w", breadcrumbText(listOf("x", "y", "z", "w")))
    }
}
