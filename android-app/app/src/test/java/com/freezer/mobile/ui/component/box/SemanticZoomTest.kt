package com.freezer.mobile.ui.component.box

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bounded semantic zoom: the maths behind the box map.
 *
 * These pin the three things the request specifies numerically - the fit size, the per-box
 * maximum zoom, and the hysteresis bands - so a later layout tweak cannot silently make the
 * zoom range wrong (for example by re-introducing a hard-coded `2f`).
 */
class SemanticZoomTest {

    @Test
    fun `fit size solves both axes and the smaller one wins`() {
        // 9x9 on a 411dp phone inside a 520dp card:
        //   width  (379 - 20 axis - 2*9 gaps) / 9 = 37.9
        //   height (520 - 2*8 gaps) / 10 rows+header = 50.4
        val cell = fitWellSize(
            availableWidth = 379.dp,
            availableHeight = 520.dp,
            rows = 9,
            cols = 9,
        )
        assertEquals(37.9f, cell.value, 0.05f)
    }

    @Test
    fun `a tall narrow box is limited by height and a wide one by width`() {
        val tall = fitWellSize(600.dp, 300.dp, rows = 10, cols = 2)
        val wide = fitWellSize(300.dp, 600.dp, rows = 2, cols = 10)
        assertEquals(25.6f, tall.value, 0.2f) // (300 - 2*9 gaps) / (10 rows + header)
        assertEquals(26.0f, wide.value, 0.2f) // (300 - 20 axis - 2*10 gaps) / 10
    }

    @Test
    fun `fit never exceeds the design maximum so a small box gets no zoom range`() {
        // A 5x5 box fits at well over 60dp, so it must open AT 60dp and stay there.
        val cell = fitWellSize(380.dp, 500.dp, rows = 5, cols = 5)
        assertEquals(60f, cell.value, 0f)
        assertEquals(1f, maxZoomFor(cell), 0f)
    }

    @Test
    fun `max zoom is derived per box instead of being a fixed factor`() {
        // The request's own table: 34 -> 1.76x, 39 -> 1.54x, 30 -> 2.00x, 60 -> 1.00x.
        assertEquals(1.76f, maxZoomFor(34.dp), 0.01f)
        assertEquals(1.54f, maxZoomFor(39.dp), 0.01f)
        assertEquals(2.00f, maxZoomFor(30.dp), 0.01f)
        assertEquals(1.00f, maxZoomFor(60.dp), 0f)
    }

    @Test
    fun `zoom can never go below one even if a caller passes a too-large base`() {
        assertEquals(1f, maxZoomFor(80.dp), 0f)
        assertEquals(1f, maxZoomFor(0.dp), 0f)
    }

    @Test
    fun `well size follows the zoom continuously`() {
        assertEquals(34f, wellSizeFor(34.dp, 1f).value, 0.01f)
        assertEquals(51f, wellSizeFor(34.dp, 1.5f).value, 0.01f)
        assertEquals(60f, wellSizeFor(34.dp, 1.764f).value, 0.05f)
    }

    @Test
    fun `level thresholds sit at the requested fractions of the maximum`() {
        assertEquals(SemanticZoomLevel.COMPACT, resolveZoomLevel(34.dp))
        assertEquals(SemanticZoomLevel.COMPACT, resolveZoomLevel(40.dp)) // 0.67 < 0.68
        assertEquals(SemanticZoomLevel.MEDIUM, resolveZoomLevel(41.dp)) // 0.683
        assertEquals(SemanticZoomLevel.MEDIUM, resolveZoomLevel(52.dp)) // 0.867 < 0.88
        assertEquals(SemanticZoomLevel.DETAIL, resolveZoomLevel(53.dp)) // 0.883
        assertEquals(SemanticZoomLevel.DETAIL, resolveZoomLevel(60.dp))
    }

    @Test
    fun `hysteresis keeps a level until the well clearly leaves it`() {
        // MEDIUM entered at 41dp, left only below 37dp (0.62 * 60).
        assertEquals(SemanticZoomLevel.MEDIUM, nextZoomLevel(SemanticZoomLevel.MEDIUM, 38.dp))
        assertEquals(SemanticZoomLevel.COMPACT, nextZoomLevel(SemanticZoomLevel.MEDIUM, 36.dp))
        // COMPACT must climb all the way back to 41dp to become MEDIUM again.
        assertEquals(SemanticZoomLevel.COMPACT, nextZoomLevel(SemanticZoomLevel.COMPACT, 40.dp))
        // DETAIL entered at 53dp, left only below 49dp (0.82 * 60).
        assertEquals(SemanticZoomLevel.DETAIL, nextZoomLevel(SemanticZoomLevel.DETAIL, 50.dp))
        assertEquals(SemanticZoomLevel.MEDIUM, nextZoomLevel(SemanticZoomLevel.DETAIL, 48.dp))
        // A big jump still lands on the right level immediately.
        assertEquals(SemanticZoomLevel.DETAIL, nextZoomLevel(SemanticZoomLevel.COMPACT, 55.dp))
        assertEquals(SemanticZoomLevel.COMPACT, nextZoomLevel(SemanticZoomLevel.DETAIL, 30.dp))
    }

    @Test
    fun `a null level behaves like the first reading`() {
        assertEquals(SemanticZoomLevel.COMPACT, nextZoomLevel(null, 30.dp))
        assertEquals(SemanticZoomLevel.MEDIUM, nextZoomLevel(null, 45.dp))
        assertEquals(SemanticZoomLevel.DETAIL, nextZoomLevel(null, 58.dp))
    }

    @Test
    fun `map content includes the axis column and the header row`() {
        // 9 columns at 34dp: 20 axis + 2 gap + 306 + 8*2 inter-column gaps = 344
        assertEquals(344f, mapContentWidth(34.dp, 9).value, 0.01f)
        // 9 rows: 34 header + 9*36 - 2 (no trailing gap) = 356
        assertEquals(356f, mapContentHeight(34.dp, 9).value, 0.01f)
    }

    @Test
    fun `pan is clamped to the content and pinned at zero when it fits`() {
        assertEquals(-100f, clampPanOffset(-100f, contentSize = 800f, viewportSize = 400f), 0f)
        assertEquals(-400f, clampPanOffset(-9999f, contentSize = 800f, viewportSize = 400f), 0f)
        assertEquals(0f, clampPanOffset(120f, contentSize = 800f, viewportSize = 400f), 0f)
        // Fit to screen: nothing may move.
        assertEquals(0f, clampPanOffset(-50f, contentSize = 300f, viewportSize = 400f), 0f)
    }

    @Test
    fun `pan anchors on the pitch so gaps do not drift the content`() {
        // Centroid at 100, no pan, content at 0, pitch doubling: the point under the finger
        // must stay under the finger.
        assertEquals(
            -100f,
            anchoredPanOffset(centroid = 100f, pan = 0f, offset = 0f, oldPitch = 36f, newPitch = 72f),
            0.01f,
        )
        // A pure drag (pitch unchanged) is just an offset.
        assertEquals(
            30f,
            anchoredPanOffset(centroid = 100f, pan = 30f, offset = 0f, oldPitch = 36f, newPitch = 36f),
            0.01f,
        )
    }

    @Test
    fun `label style grows text only slightly per level`() {
        val compact = wellLabelStyle(SemanticZoomLevel.COMPACT)
        val medium = wellLabelStyle(SemanticZoomLevel.MEDIUM)
        val detail = wellLabelStyle(SemanticZoomLevel.DETAIL)
        // 10 / 11 / 12 sp with 1 / 2 / 2 lines, as specified.
        assertEquals(10f, compact.fontSizeSp, 0f)
        assertEquals(11f, medium.fontSizeSp, 0f)
        assertEquals(12f, detail.fontSizeSp, 0f)
        assertEquals(1, compact.maxLines)
        assertEquals(2, medium.maxLines)
        assertEquals(2, detail.maxLines)
        assertTrue(compact.paddingDp < medium.paddingDp)
    }

    @Test
    fun `label fitting keeps at least one character and respects width`() {
        // 30dp at 10sp fits ~5 Latin characters (0.58 em each).
        assertEquals(5, fitLabelChars("ADISIMIAN", 30f, 10f))
        // CJK glyphs are a full em: only 3 fit in the same 30dp.
        assertEquals(3, fitLabelChars("黑猩猩腺病毒", 30f, 10f))
        // Never returns zero for a non-empty string, even in an impossibly narrow well.
        assertEquals(1, fitLabelChars("HFB", 4f, 10f))
        assertEquals(0, fitLabelChars("", 30f, 10f))
    }
}
