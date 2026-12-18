package com.freezer.mobile.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType

/**
 * Structural proof that the LIST queries cannot read the unbounded JSON columns.
 *
 * The real incident: one row's `vialUpdatedAtJson` reached 2.4 MB and
 * `BoxDao.all()` (`SELECT *`) threw
 * `SQLiteBlobTooBigException: Row too big to fit into CursorWindow`, taking the whole library
 * down and leaving the UI on "正在同步…" with a green badge.
 *
 * Room's generated SQL is not available on the JVM, so these tests assert the property that
 * MAKES the fix work: every list query returns [BoxListRow], a type that physically has no
 * `vialsJson` / `vialUpdatedAtJson` field. If someone reverts a list query to
 * `List<BoxEntity>` - or to `SELECT *` behind an entity return type - this fails.
 */
class BoxDaoProjectionTest {

    /** Every DAO method whose job is "list the containers". */
    private val listQueries = listOf("all", "observeAll", "byFolder", "recentlyFilled")

    /**
     * The declared return type of [method], looking THROUGH Kotlin's `suspend` erasure.
     *
     * A `suspend fun all(): List<BoxListRow>` compiles to `Object all(Continuation)`, so plain
     * `returnType` is useless - the real type is the generic argument of the
     * `Continuation<? super List<BoxListRow>>` parameter.
     */
    private fun effectiveReturnType(method: Method): String {
        val last = method.genericParameterTypes.lastOrNull()
        if (last is ParameterizedType &&
            last.rawType.typeName.contains("Continuation", ignoreCase = true)
        ) {
            val arg = last.actualTypeArguments.firstOrNull()
            if (arg is ParameterizedType) return arg.toString()
            if (arg != null) return arg.typeName
        }
        return method.genericReturnType.typeName
    }

    @Test
    fun `list queries return the projection, never the full entity`() {
        for (name in listQueries) {
            val methods = BoxDao::class.java.methods.filter { it.name == name }
            assertTrue("BoxDao.$name() must exist", methods.isNotEmpty())
            for (method in methods) {
                val type = effectiveReturnType(method)
                assertFalse(
                    "BoxDao.$name() must not return BoxEntity (it would read the big columns): $type",
                    type.contains("BoxEntity"),
                )
                assertTrue(
                    "BoxDao.$name() must expose BoxListRow: $type",
                    type.contains("BoxListRow"),
                )
            }
        }
    }

    @Test
    fun `the projection type has no big text column`() {
        val names = BoxListRow::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("BoxListRow must not carry vialsJson", names.contains("vialsJson"))
        assertFalse("BoxListRow must not carry vialUpdatedAtJson", names.contains("vialUpdatedAtJson"))
    }

    @Test
    fun `the detail query still returns the full entity with the big columns`() {
        // Detail must keep working: it is what loads vials for the grid.
        val byId = BoxDao::class.java.methods.firstOrNull { it.name == "byId" }
        assertTrue("BoxDao.byId() must exist", byId != null)
        val type = effectiveReturnType(byId!!)
        assertTrue("byId() must return BoxEntity, was: $type", type.endsWith("BoxEntity"))

        val fields = BoxEntity::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("BoxEntity keeps vialsJson for the detail path", fields.contains("vialsJson"))
        assertTrue("BoxEntity keeps vialUpdatedAtJson", fields.contains("vialUpdatedAtJson"))
    }

    @Test
    fun `widening the projection to an entity never fabricates the big columns`() {
        val row = BoxListRow(
            id = "b1",
            folderId = "f1",
            name = "容器",
            nameEn = "",
            rows = 9,
            cols = 9,
            rowLabelsJson = null,
            colLabelsJson = null,
            visibility = "public",
            ownerUsername = "",
            sampleCount = 3,
            capacity = 81,
            boxRev = 1,
            contentHash = "h",
            hasDetail = true,
            filledAt = 0L,
        )
        val entity = row.toEntity()
        assertEquals("b1", entity.id)
        assertEquals(3, entity.sampleCount)
        // The whole point: a list row carries no vials payload by construction.
        assertEquals(null, entity.vialsJson)
        assertEquals(null, entity.vialUpdatedAtJson)
    }
}
