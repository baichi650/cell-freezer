package com.freezer.mobile.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 屏幕安全区域 compensation rules.
 *
 * The feature is additive by design (`final = system + offset`): it must never be able to
 * REPLACE the system inset, because the system value is right on almost every device and the
 * only real failure is an OEM under-reporting a notch. These tests lock that in, plus the
 * clamping that keeps a slider (or a hand-edited DataStore value) from pushing content off
 * screen.
 */
class SafeAreaOffsetTest {

    @Test
    fun `default is no compensation at all`() {
        val offset = SafeAreaOffset()
        assertTrue(offset.isDefault)
        assertEquals(emptyList<String>(), offset.changedSides)
    }

    @Test
    fun `each side is independent`() {
        assertFalse(SafeAreaOffset(top = 1).isDefault)
        assertFalse(SafeAreaOffset(bottom = 1).isDefault)
        assertFalse(SafeAreaOffset(start = 1).isDefault)
        assertFalse(SafeAreaOffset(end = 1).isDefault)
    }

    @Test
    fun `changed sides are described in the same order the UI shows them`() {
        val offset = SafeAreaOffset(top = 8, bottom = 4, start = 2, end = 16)
        assertEquals(listOf("上 8dp", "下 4dp", "左 2dp", "右 16dp"), offset.changedSides)
        // Only the non-zero sides are mentioned, so the summary reads as a diff.
        assertEquals(listOf("下 4dp"), SafeAreaOffset(bottom = 4).changedSides)
    }

    @Test
    fun `clamping keeps every side inside the slider range`() {
        val wild = SafeAreaOffset(top = 999, bottom = -20, start = 500, end = -1)
        val clamped = wild.clamped()
        assertEquals(SafeAreaOffset.MAX_VERTICAL, clamped.top)
        assertEquals(0, clamped.bottom)
        assertEquals(SafeAreaOffset.MAX_HORIZONTAL, clamped.start)
        assertEquals(0, clamped.end)
    }

    @Test
    fun `clamping a legal value changes nothing`() {
        val legal = SafeAreaOffset(top = 48, bottom = 12, start = 32, end = 0)
        assertEquals(legal, legal.clamped())
    }

    @Test
    fun `the ranges match the documented sliders`() {
        // 0-48 vertical / 0-32 horizontal, as specified. If a range moves, the UI hint text
        // and these constants must move together.
        assertEquals(48, SafeAreaOffset.MAX_VERTICAL)
        assertEquals(32, SafeAreaOffset.MAX_HORIZONTAL)
    }
}
