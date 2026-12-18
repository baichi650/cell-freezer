package com.freezer.mobile.ui.component.fridge

import org.junit.Assert.assertEquals
import org.junit.Test

class FridgeSegmentedNavigationTest {
    @Test
    fun `three or fewer fridges all stay visible`() {
        assertEquals(SegmentWindow(0, 3), segmentWindow(2, 3))
        assertEquals(SegmentWindow(0, 1), segmentWindow(0, 1))
    }

    @Test
    fun `long list keeps selected fridge inside three segment window`() {
        assertEquals(SegmentWindow(0, 3), segmentWindow(0, 8))
        assertEquals(SegmentWindow(2, 5), segmentWindow(3, 8))
        assertEquals(SegmentWindow(5, 8), segmentWindow(7, 8))
    }

    @Test
    fun `selection fraction interpolates between current and next segment`() {
        assertEquals(0f, segmentPuckFraction(0, 3, 0f))
        assertEquals(1f / 6f, segmentPuckFraction(0, 3, 0.5f))
        assertEquals(1f / 3f, segmentPuckFraction(1, 3, 0f))
        assertEquals(2f / 3f, segmentPuckFraction(2, 3, 0.5f), 0.0001f)
    }

    @Test
    fun `short labels are bounded and never empty`() {
        assertEquals("A 冰箱", segmentShortLabel("A 冰箱"))
        assertEquals("细胞房…", segmentShortLabel("细胞房 A 冰箱"))
        assertEquals("冰箱", segmentShortLabel("  "))
    }

    @Test
    fun `single fridge never divides by zero`() {
        assertEquals(0f, segmentPuckFraction(0, 1, 0.5f))
    }
}
