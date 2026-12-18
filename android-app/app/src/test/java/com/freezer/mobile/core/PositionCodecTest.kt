package com.freezer.mobile.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Position keys are `row-col`; `A1`-style labels are display only.
 *
 * Submitting a label key would create a "ghost" position the server accepts but
 * the web client never shows, so these tests guard the boundary.
 */
class PositionCodecTest {

    @Test
    fun `key is one-based row dash col`() {
        assertEquals("1-1", PositionCodec.toKey(1, 1))
        assertEquals("9-12", PositionCodec.toKey(9, 12))
    }

    @Test
    fun `parse accepts only row-col`() {
        assertEquals(1 to 1, PositionCodec.parse("1-1"))
        assertEquals(9 to 12, PositionCodec.parse("9-12"))
        assertNull(PositionCodec.parse("A1"))
        assertNull(PositionCodec.parse("1-"))
        assertNull(PositionCodec.parse(""))
    }

    @Test
    fun `display label falls back to excel columns`() {
        assertEquals("A1", PositionCodec.display("1-1", null, null))
        assertEquals("C7", PositionCodec.display("3-7", null, null))
        assertEquals("A1", PositionCodec.display("1-1", null, null))
    }

    @Test
    fun `display label honours custom labels`() {
        val rows = listOf("甲", "乙")
        val cols = listOf("一", "二")
        assertEquals("甲一", PositionCodec.display("1-1", rows, cols))
        assertEquals("乙二", PositionCodec.display("2-2", rows, cols))
    }

    @Test
    fun `blank custom label falls back to default`() {
        assertEquals("A1", PositionCodec.display("1-1", listOf(""), listOf("")))
    }

    @Test
    fun `row major ordering`() {
        val positions = listOf("2-1", "1-2", "1-1", "10-1", "2-10")
        val sorted = positions.sortedWith(PositionCodec.rowMajor)
        assertEquals(listOf("1-1", "1-2", "2-1", "2-10", "10-1"), sorted)
    }

    @Test
    fun `excel columns beyond z`() {
        assertEquals("Z1", PositionCodec.display("26-1", null, null))
        assertEquals("AA1", PositionCodec.display("27-1", null, null))
        assertEquals("AB1", PositionCodec.display("28-1", null, null))
    }

    @Test
    fun `labels never leak into the key`() {
        // The one invariant that would silently corrupt data if broken.
        val key = PositionCodec.toKey(3, 7)
        assertTrue(key.contains('-'))
        assertTrue(key.all { it.isDigit() || it == '-' })
        assertEquals("3-7", key)
    }
}
