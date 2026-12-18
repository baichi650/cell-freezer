package com.freezer.mobile.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoxMapGeometryTest {

    @Test
    fun `content height includes header and inter-row gaps but no trailing gap`() {
        // Header 40 + row 40 + gap 2 + row 40 + gap 2 + row 40 = 164. The Column never
        // emits a gap after the last row, so a trailing gap would be phantom content
        // that can never be scrolled into view.
        assertEquals(164f, boxMapContentHeight(cellSize = 40f, gap = 2f, rows = 3), 0f)
        assertEquals(40f, boxMapRowStart(row = 1, cellSize = 40f, gap = 2f), 0f)
        assertEquals(124f, boxMapRowStart(row = 3, cellSize = 40f, gap = 2f), 0f)

        // The last row ends exactly on the content edge.
        val lastRowStart = boxMapRowStart(row = 3, cellSize = 40f, gap = 2f)
        assertEquals(164f, lastRowStart + 40f, 0f)
    }

    @Test
    fun `content width includes the axis column and inter-column gaps but no trailing gap`() {
        // Axis 20 + column 40 + gap 2 + column 40 + gap 2 + column 40 = 146.
        assertEquals(
            146f,
            boxMapContentWidth(axisWidth = 20f, cellSize = 40f, gap = 2f, cols = 3),
            0f,
        )

        // Last column starts at 20 + 2 + 2 * 42 = 106 and ends exactly at 146.
        val lastColStart = 20f + 2f + 2 * (40f + 2f)
        assertEquals(106f, lastColStart, 0f)
        assertEquals(146f, lastColStart + 40f, 0f)
    }

    @Test
    fun `single row and single column grid ends exactly at the content edge`() {
        // A 1x1 grid lays out header (40) + one data row (40) vertically, and
        // axis (20) + gap (2) + one column (40) horizontally.
        assertEquals(80f, boxMapContentHeight(cellSize = 40f, gap = 2f, rows = 1), 0f)
        assertEquals(
            62f,
            boxMapContentWidth(axisWidth = 20f, cellSize = 40f, gap = 2f, cols = 1),
            0f,
        )
        assertEquals(40f, boxMapRowStart(row = 1, cellSize = 40f, gap = 2f), 0f)
    }

    @Test
    fun `last row is fully visible at maximum vertical scroll`() {
        val contentHeight = boxMapContentHeight(cellSize = 40f, gap = 2f, rows = 7)
        val viewportHeight = 130f
        val lastRowStart = boxMapRowStart(row = 7, cellSize = 40f, gap = 2f)
        val scroll = boxMapCenteredScrollOffset(
            targetStart = lastRowStart,
            targetSize = 40f,
            viewportSize = viewportHeight,
            contentSize = contentHeight,
        )

        assertEquals(contentHeight - viewportHeight, scroll, 0f)
        assertTrue(lastRowStart >= scroll)
        assertTrue(lastRowStart + 40f <= scroll + viewportHeight)
    }

    @Test
    fun `last column is fully visible at maximum horizontal scroll`() {
        val contentWidth = boxMapContentWidth(axisWidth = 20f, cellSize = 40f, gap = 2f, cols = 10)
        val viewportWidth = 200f
        val lastColStart = 20f + 2f + 9 * (40f + 2f)
        val scroll = boxMapCenteredScrollOffset(
            targetStart = lastColStart,
            targetSize = 40f,
            viewportSize = viewportWidth,
            contentSize = contentWidth,
        )

        // 20 axis + 10 columns of 40 + 9 inter-column gaps of 2 = 440.
        assertEquals(440f, contentWidth, 0f)
        assertEquals(contentWidth - viewportWidth, scroll, 0f)
        assertTrue(lastColStart >= scroll)
        assertTrue(lastColStart + 40f <= scroll + viewportWidth)
    }

    @Test
    fun `one row still accounts for header when viewport is short`() {
        val contentHeight = boxMapContentHeight(cellSize = 40f, gap = 2f, rows = 1)
        val lastRowStart = boxMapRowStart(row = 1, cellSize = 40f, gap = 2f)
        val scroll = boxMapCenteredScrollOffset(
            targetStart = lastRowStart,
            targetSize = 40f,
            viewportSize = 50f,
            contentSize = contentHeight,
        )

        // 40 - (50 - 40) / 2 = 35, clamped to the real scrollable extent 80 - 50 = 30.
        assertEquals(30f, scroll, 0f)
        assertEquals(40f, lastRowStart, 0f)
        assertTrue(lastRowStart + 40f <= scroll + 50f)
    }

    @Test
    fun `small grid and first row do not scroll beyond origin`() {
        val contentHeight = boxMapContentHeight(cellSize = 40f, gap = 2f, rows = 1)
        val firstRowStart = boxMapRowStart(row = 1, cellSize = 40f, gap = 2f)

        assertEquals(0f, boxMapCenteredScrollOffset(
            targetStart = firstRowStart,
            targetSize = 40f,
            viewportSize = 200f,
            contentSize = contentHeight,
        ), 0f)
        assertEquals(0f, boxMapCenteredScrollOffset(
            targetStart = 0f,
            targetSize = 40f,
            viewportSize = 100f,
            contentSize = 460f,
        ), 0f)
    }

    @Test
    fun `small grid narrower than the viewport never scrolls horizontally`() {
        // 3 columns: content 146dp inside a 320dp viewport.
        val contentWidth = boxMapContentWidth(axisWidth = 20f, cellSize = 40f, gap = 2f, cols = 3)

        assertEquals(0f, boxMapCenteredScrollOffset(
            targetStart = 20f + 2f,
            targetSize = 40f,
            viewportSize = 320f,
            contentSize = contentWidth,
        ), 0f)
        assertEquals(0f, boxMapCenteredScrollOffset(
            targetStart = 20f + 2f + 2 * 42f,
            targetSize = 40f,
            viewportSize = 320f,
            contentSize = contentWidth,
        ), 0f)
    }
}