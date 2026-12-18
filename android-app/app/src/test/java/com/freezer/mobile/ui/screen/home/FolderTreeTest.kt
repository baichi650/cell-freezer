package com.freezer.mobile.ui.screen.home

import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.data.db.FolderEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Folder-tree geometry and workspace selection.
 *
 * These are the rules the drawer and the fridge workspace both depend on, so they are
 * tested without Compose or Room: sibling order, ancestor auto-expansion, cycle and
 * orphan safety, stale-selection fallback, and the folder -> shelves/boxes mapping.
 */
class FolderTreeTest {

    private fun folder(
        id: String,
        name: String = id,
        parentId: String? = null,
        sortOrder: Int? = null,
        noAccess: Boolean = false,
        visibility: String = "public",
    ) = FolderEntity(
        id = id,
        name = name,
        nameEn = "",
        parentId = parentId,
        totalBoxes = 0,
        totalSamples = 0,
        totalCapacity = 0,
        visibility = visibility,
        ownerUsername = "alice",
        sortOrder = sortOrder,
        noAccess = noAccess,
        updatedAt = 0L,
    )

    private fun box(
        id: String,
        folderId: String,
        name: String = id,
        sampleCount: Int = 0,
        capacity: Int = 81,
        visibility: String = "public",
    ) = BoxEntity(
        id = id,
        folderId = folderId,
        name = name,
        nameEn = "",
        rows = 9,
        cols = 9,
        rowLabelsJson = null,
        colLabelsJson = null,
        visibility = visibility,
        ownerUsername = "alice",
        sampleCount = sampleCount,
        capacity = capacity,
        boxRev = 1,
        contentHash = "h",
        hasDetail = false,
        vialsJson = null,
        vialUpdatedAtJson = null,
        filledAt = 0L,
    )

    // ---------------------------------------------------------------- ordering

    @Test
    fun `siblings follow sortOrder and then name`() {
        val folders = listOf(
            folder("c", name = "C", sortOrder = 3),
            folder("a", name = "A", sortOrder = 1),
            folder("b", name = "B", sortOrder = 2),
            folder("z", name = "Z", sortOrder = null),
        )
        assertEquals(listOf("a", "b", "c", "z"), childFoldersOf(null, folders).map { it.id })
    }

    @Test
    fun `children are scoped to their parent`() {
        val folders = listOf(
            folder("root1"),
            folder("kid1", parentId = "root1"),
            folder("kid2", parentId = "root1"),
            folder("other", parentId = "root2"),
            folder("root2"),
        )
        assertEquals(listOf("kid1", "kid2"), childFoldersOf("root1", folders).map { it.id })
        assertEquals(listOf("root1", "root2"), childFoldersOf(null, folders).map { it.id })
    }

    // ---------------------------------------------------------------- tree

    @Test
    fun `tree is pre-order and respects expansion`() {
        val folders = listOf(
            folder("a"),
            folder("a1", parentId = "a"),
            folder("a1x", parentId = "a1"),
            folder("b"),
        )

        val collapsed = buildFolderTree(folders, emptyList(), expanded = emptySet())
        assertEquals(listOf("a", "b"), collapsed.map { it.folder.id })
        assertTrue(collapsed.first { it.folder.id == "a" }.hasChildren)

        val oneOpen = buildFolderTree(folders, emptyList(), expanded = setOf("a"))
        assertEquals(listOf("a", "a1", "b"), oneOpen.map { it.folder.id })
        assertEquals(1, oneOpen.first { it.folder.id == "a1" }.depth)
        assertFalse(oneOpen.first { it.folder.id == "a1" }.hasChildren.not())
    }

    @Test
    fun `tree reports box counts per folder`() {
        val folders = listOf(folder("a"), folder("b"))
        val boxes = listOf(box("x", "a"), box("y", "a"), box("z", "b"))
        val tree = buildFolderTree(folders, boxes, expanded = emptySet())
        assertEquals(2, tree.first { it.folder.id == "a" }.boxCount)
        assertEquals(1, tree.first { it.folder.id == "b" }.boxCount)
    }

    @Test
    fun `a parentId cycle does not recurse and is dropped`() {
        // a <-> b: neither is reachable from the root, so neither may be rendered.
        val folders = listOf(
            folder("a", parentId = "b"),
            folder("b", parentId = "a"),
            folder("real"),
        )
        val tree = buildFolderTree(folders, emptyList(), expanded = setOf("a", "b"))
        assertEquals(listOf("real"), tree.map { it.folder.id })
    }

    @Test
    fun `a self-parenting folder is dropped rather than promoted`() {
        val folders = listOf(folder("loop", parentId = "loop"), folder("ok"))
        val tree = buildFolderTree(folders, emptyList(), expanded = setOf("loop"))
        assertEquals(listOf("ok"), tree.map { it.folder.id })
    }

    @Test
    fun `an orphan whose parent is invisible is dropped`() {
        val folders = listOf(folder("orphan", parentId = "missing"), folder("ok"))
        val tree = buildFolderTree(folders, emptyList(), expanded = setOf("missing"))
        assertEquals(listOf("ok"), tree.map { it.folder.id })
    }

    // ---------------------------------------------------------------- ancestors

    @Test
    fun `ancestors are returned root-first so the branch can be opened`() {
        val folders = listOf(folder("a"), folder("b", parentId = "a"), folder("c", parentId = "b"))
        assertEquals(listOf("a", "b"), ancestorsOf("c", folders))
        assertEquals(emptyList<String>(), ancestorsOf("a", folders))
        assertEquals(emptyList<String>(), ancestorsOf(null, folders))
    }

    @Test
    fun `ancestor walk survives a broken chain`() {
        val folders = listOf(folder("x", parentId = "y"), folder("y", parentId = "x"))
        // Must terminate; the exact contents matter less than not hanging.
        val chain = ancestorsOf("x", folders)
        assertTrue(chain.size <= 2)
    }

    // ---------------------------------------------------------------- breadcrumb

    @Test
    fun `breadcrumb walks from root to the selection`() {
        val folders = listOf(folder("a", name = "A"), folder("b", name = "B", parentId = "a"))
        assertEquals(listOf("A", "B"), breadcrumbOf("b", folders).map { it.name })
        assertTrue(breadcrumbOf(null, folders).isEmpty())
    }

    // ---------------------------------------------------------------- selection

    @Test
    fun `a deleted or unknown selection falls back to root`() {
        val folders = listOf(folder("a"))
        assertNull(resolveSelection("gone", folders))
        assertEquals("a", resolveSelection("a", folders))
        assertNull(resolveSelection(null, folders))
    }

    @Test
    fun `an inaccessible placeholder cannot stay selected`() {
        val folders = listOf(folder("secret", noAccess = true))
        assertNull(resolveSelection("secret", folders))
    }

    // ---------------------------------------------------------------- workspace mapping

    @Test
    fun `workspace maps the selection onto shelves and boxes`() {
        val folders = listOf(folder("root"), folder("shelf", parentId = "root"))
        val boxes = listOf(box("tank", "root", name = "Tank"), box("other", "shelf"))
        assertEquals(listOf("shelf"), childFoldersOf("root", folders).map { it.id })
        assertEquals(listOf("tank"), boxesInFolder("root", boxes).map { it.id })
    }

    @Test
    fun `boxes are sorted by name`() {
        val boxes = listOf(
            box("2", "f", name = "Zeta"),
            box("1", "f", name = "Alpha"),
        )
        assertEquals(listOf("Alpha", "Zeta"), boxesInFolder("f", boxes).map { it.name })
    }

    @Test
    fun `occupancy sums samples and capacity and clamps the ratio`() {
        val boxes = listOf(
            box("a", "f", sampleCount = 75, capacity = 81),
            box("b", "f", sampleCount = 0, capacity = 81),
        )
        val occ = occupancyOf(boxes)
        assertEquals(2, occ.boxes)
        assertEquals(75, occ.samples)
        assertEquals(162, occ.capacity)
        assertTrue(occ.ratio in 0f..1f)

        // Guards against a server payload with capacity 0.
        assertEquals(0f, occupancyOf(listOf(box("c", "f", sampleCount = 5, capacity = 0))).ratio, 0f)
    }

    @Test
    fun `negative counts from a bad payload do not poison the summary`() {
        val occ = occupancyOf(listOf(box("a", "f", sampleCount = -5, capacity = -1)))
        assertEquals(0, occ.samples)
        assertEquals(0, occ.capacity)
        assertEquals(0f, occ.ratio, 0f)
    }

    // ---------------------------------------------------------------- search

    @Test
    fun `folder search matches names case-insensitively and keeps ancestors`() {
        val folders = listOf(
            folder("a", name = "液氮区"),
            folder("b", name = "Liquid Nitrogen", parentId = "a"),
            folder("c", name = "Unrelated", parentId = "a"),
        )
        assertEquals(setOf("b", "a"), matchFolders("nitrogen", folders))
        assertEquals(setOf("a"), matchFolders("液氮", folders))
        assertTrue(matchFolders("", folders).isEmpty())
        assertTrue(matchFolders("nothing-here", folders).isEmpty())
    }

    // ------------------------------------------------- containers nested in the tree

    @Test
    fun `containers belong to their own folder only`() {
        val boxes = listOf(
            box("b1", folderId = "a"),
            box("b2", folderId = "a"),
            box("b3", folderId = "c"),
        )
        // The drawer nests these under their parent row; a container must never be listed
        // under a folder it does not live in (that is what made "树" a folder list plus one
        // detached block of containers).
        assertEquals(listOf("b1", "b2"), containersOfFolder("a", boxes).map { it.id })
        assertEquals(listOf("b3"), containersOfFolder("c", boxes).map { it.id })
        assertTrue(containersOfFolder("unknown", boxes).isEmpty())
    }

    @Test
    fun `containers are ordered by name`() {
        val boxes = listOf(
            box("z", folderId = "a", name = "zeta"),
            box("a", folderId = "a", name = "Alpha"),
            box("m", folderId = "a", name = "beta"),
        )
        assertEquals(listOf("Alpha", "beta", "zeta"), containersOfFolder("a", boxes).map { it.name })
    }

    @Test
    fun `root containers are the ones with no folder`() {
        val boxes = listOf(
            box("r1", folderId = ""),
            box("r2", folderId = "a"),
        )
        assertEquals(listOf("r1"), rootContainers(boxes).map { it.id })
    }

    @Test
    fun `private scope never shows public containers`() {
        // THE FIRST BUG: the 私密 filter used to be applied to folder rows only, while the
        // container block ignored it - so a public container appeared the moment 私密 was
        // selected.
        val folders = listOf(folder("a", parentId = null))
        val boxes = listOf(
            box("pub", folderId = "a", visibility = "public"),
            box("priv", folderId = "a", visibility = "private"),
        )
        assertEquals("none of a public container may pass 私密", emptyList<String>(),
            containersOfFolder("a", boxes, FolderScope.PRIVATE, folders)
                .filter { it.visibility != "private" }
                .map { it.id })
        assertEquals(
            listOf("priv"),
            containersOfFolder("a", boxes, FolderScope.PRIVATE, folders).map { it.id },
        )
        assertEquals(
            listOf("pub"),
            containersOfFolder("a", boxes, FolderScope.PUBLIC, folders).map { it.id },
        )
        assertEquals(
            listOf("priv", "pub"),
            containersOfFolder("a", boxes, FolderScope.ALL, folders).map { it.id },
        )
    }

    @Test
    fun `a private container inside a PUBLIC folder is reachable in 私密`() {
        // THE REPORTED BUG: 已转为私密，但私密里看不到我的容器. The container was private, its
        // folder was not; the drawer filtered the FOLDER out of 私密, so the container row never
        // rendered at all. The desktop client's rule is effective visibility (own flag OR any
        // private ancestor), and the slice must also emit the ancestor chain that leads to a
        // match.
        val folders = listOf(
            folder("root", parentId = null),
            folder("sub", parentId = "root"),
        )
        val boxes = listOf(box("secret", folderId = "sub", visibility = "private"))
        val scoped = foldersInScope(folders, boxes, FolderScope.PRIVATE)
        assertTrue("the private container's folder must be reachable", "sub" in scoped)
        assertTrue("its ancestors must be reachable too", "root" in scoped)
        assertEquals(
            listOf("secret"),
            containersOfFolder("sub", boxes, FolderScope.PRIVATE, folders).map { it.id },
        )
        // …and it must NOT leak into 公开.
        assertTrue(containersOfFolder("sub", boxes, FolderScope.PUBLIC, folders).isEmpty())
    }

    @Test
    fun `containers inherit privacy from a private folder`() {
        // The opposite direction: a container whose own flag is still "public" but which sits
        // under a private folder. It used to appear in NEITHER slice (its own flag said public,
        // its folder was hidden from 公开).
        val folders = listOf(
            folder("root", parentId = null),
            folder("vault", parentId = "root", visibility = "private"),
        )
        val boxes = listOf(box("inherited", folderId = "vault", visibility = "public"))
        assertEquals(
            listOf("inherited"),
            containersOfFolder("vault", boxes, FolderScope.PRIVATE, folders).map { it.id },
        )
        assertTrue(containersOfFolder("vault", boxes, FolderScope.PUBLIC, folders).isEmpty())
        val scoped = foldersInScope(folders, boxes, FolderScope.PRIVATE)
        assertTrue("vault" in scoped && "root" in scoped)
    }

    @Test
    fun `the public slice keeps public folders reachable through a private ancestor chain`() {
        val folders = listOf(
            folder("root", parentId = null),
            folder("vault", parentId = "root", visibility = "private"),
            folder("inside", parentId = "vault"),
        )
        val boxes = listOf(box("p", folderId = "inside", visibility = "public"))
        val scoped = foldersInScope(folders, boxes, FolderScope.PUBLIC)
        // `inside` is under a private ancestor, so neither it nor `p` is public.
        assertTrue("inside" !in scoped)
        assertTrue("p is under a private chain", containersOfFolder("inside", boxes, FolderScope.PUBLIC, folders).isEmpty())
    }

    @Test
    fun `empty folders keep their own slice`() {
        val folders = listOf(
            folder("open", parentId = null),
            folder("locked", parentId = null, visibility = "private"),
        )
        val priv = foldersInScope(folders, emptyList(), FolderScope.PRIVATE)
        assertEquals(setOf("locked"), priv)
        assertEquals(setOf("open"), foldersInScope(folders, emptyList(), FolderScope.PUBLIC))
        assertEquals(
            setOf("open", "locked"),
            foldersInScope(folders, emptyList(), FolderScope.ALL),
        )
    }

    @Test
    fun `every folder renders its own containers, in tree order`() {
        val folders = listOf(
            folder("a", name = "液氮"),
            folder("b", name = "第三层", parentId = "a"),
        )
        val boxes = listOf(
            box("x", folderId = "a", name = "1 盒"),
            box("y", folderId = "b", name = "2 盒"),
        )
        val tree = buildFolderTree(folders, boxes, expanded = setOf("a", "b"))
        // One row per folder, and each row owns exactly its own containers: this is the
        // structure the drawer walks when it nests containers under folders.
        val nested = tree.map { node -> node.folder.id to containersOfFolder(node.folder.id, boxes).map { it.id } }
        assertEquals(listOf("a" to listOf("x"), "b" to listOf("y")), nested)
        assertEquals(1, tree.first { it.folder.id == "a" }.boxCount)
        assertEquals(1, tree.first { it.folder.id == "b" }.boxCount)
    }
}
