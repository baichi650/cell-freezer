package com.freezer.mobile.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Colour semantics must match the web client exactly, otherwise the phone and the web
 * disagree about what a folder or a container "looks like". These tests pin the rules
 * copied from `deploy-package/freezer-mobile.html`:
 *
 *  * folders index a 16-colour palette by their ROOT ancestor's position;
 *  * containers interpolate green -> yellow by occupancy and turn red at 100%.
 */
class WebColorSemanticsTest {

    private fun rootOrder(vararg ids: String) = ids.toList()

    private fun parentMap(vararg pairs: Pair<String, String?>) =
        { id: String -> pairs.toMap()[id] }

    // ---------------------------------------------------------------- folders

    @Test
    fun `root folders take the palette in order`() {
        val order = rootOrder("a", "b", "c")
        val parents = parentMap("a" to null, "b" to null, "c" to null)

        assertEquals(Color(0xFF2F80ED), WebColorSemantics.folderColor("a", order, parents))
        assertEquals(Color(0xFF27AE60), WebColorSemantics.folderColor("b", order, parents))
        assertEquals(Color(0xFFF2994A), WebColorSemantics.folderColor("c", order, parents))
    }

    @Test
    fun `a descendant inherits its root folder colour`() {
        val order = rootOrder("a", "b")
        val parents = parentMap("a" to null, "b" to null, "a1" to "a", "a1x" to "a1")
        val rootColor = WebColorSemantics.folderColor("a", order, parents)

        // Two levels down must still read as the same branch.
        assertEquals(rootColor, WebColorSemantics.folderColor("a1", order, parents))
        assertEquals(rootColor, WebColorSemantics.folderColor("a1x", order, parents))
        assertNotEquals(
            rootColor,
            WebColorSemantics.folderColor("b", order, parents),
        )
    }

    @Test
    fun `the palette wraps for more than sixteen roots`() {
        val order = (0 until 17).map { "r$it" }
        val parents = parentMap(*order.map { it to null }.toTypedArray())
        assertEquals(
            WebColorSemantics.folderColor("r0", order, parents),
            WebColorSemantics.folderColor("r16", order, parents),
        )
    }

    @Test
    fun `default location and unknown folders use the web fallbacks`() {
        val order = rootOrder("a")
        val parents = parentMap("a" to null)
        assertEquals(
            WebColorSemantics.DefaultFolder,
            WebColorSemantics.folderColor("default", order, parents),
        )
        assertEquals(
            WebColorSemantics.FolderFallback,
            WebColorSemantics.folderColor(null, order, parents),
        )
        assertEquals(
            WebColorSemantics.FolderFallback,
            WebColorSemantics.folderColor("all", order, parents),
        )
    }

    @Test
    fun `a folder outside the root list falls back instead of guessing`() {
        val order = rootOrder("a")
        val parents = parentMap("a" to null, "ghost" to "missing")
        assertEquals(
            WebColorSemantics.FolderFallback,
            WebColorSemantics.folderColor("ghost", order, parents),
        )
    }

    @Test
    fun `a parentId cycle terminates`() {
        val order = emptyList<String>()
        val parents = parentMap("x" to "y", "y" to "x")
        // Must return rather than hang; the exact colour is the fallback.
        assertEquals(WebColorSemantics.FolderFallback, WebColorSemantics.folderColor("x", order, parents))
    }

    // ---------------------------------------------------------------- containers

    @Test
    fun `empty and full containers use the fixed web colours`() {
        assertEquals(Color(0xFFD4D4D4), WebColorSemantics.occupancyColor(0))
        assertEquals(Color(0xFFEF4444), WebColorSemantics.occupancyColor(100))
        // Out-of-range inputs clamp instead of producing a new colour.
        assertEquals(Color(0xFFD4D4D4), WebColorSemantics.occupancyColor(-5))
        assertEquals(Color(0xFFEF4444), WebColorSemantics.occupancyColor(140))
    }

    @Test
    fun `hue moves from green toward yellow as the box fills`() {
        val low = WebColorSemantics.occupancyColor(10)
        val mid = WebColorSemantics.occupancyColor(50)
        val high = WebColorSemantics.occupancyColor(80)

        // Low occupancy is greener (green channel dominant), high is warmer.
        assertTrue("expected greenish at 10%", low.green >= low.red)
        assertTrue("expected warmer at 80%", high.red >= high.green)
        // The three bands must not collapse to one colour.
        assertNotEquals(low, mid)
        assertNotEquals(mid, high)
    }

    @Test
    fun `container card tint is the same web scale as the fridge structure`() {
        // deploy-package getFridgeBoxCapacityColor == getStatusColor(percent), the SAME
        // function the layer/rack/drawer colours use. The seed data's boxes are 7% and 11%
        // full; under the old 70/90 tier scale the first rendered BLUE and the second GREY.
        val seven = WebColorSemantics.occupancyColor(7)
        val eleven = WebColorSemantics.occupancyColor(11)
        // Both are definitely not the old tier colours.
        assertNotEquals(Color(0xFF0066CC), seven) // LightFreezerColors.accent (blue)
        assertNotEquals(Color(0xFF8E8E93), seven) // occupancyLow (grey)
        assertNotEquals(Color(0xFF8E8E93), eleven)
        // A low fill stays on the green side of the scale, i.e. an actual fill reading.
        assertTrue("7% should be greenish", seven.green > seven.red)
        assertTrue("11% should be greenish", eleven.green > eleven.red)
        // 7% and 11% differ, so the bar is not quantised into coarse bands.
        assertNotEquals(seven, eleven)
        // The old 70/90 tier thresholds no longer cause a jump: the colour moves smoothly
        // across each one instead of switching palette entries.
        val at69 = WebColorSemantics.occupancyColor(69)
        val at70 = WebColorSemantics.occupancyColor(70)
        val at90 = WebColorSemantics.occupancyColor(90)
        assertNotEquals(at69, at70)
        assertTrue("69->70 must stay a small step", hueStep(at69, at70) < 0.06f)
        assertTrue("90 continues the same ramp", hueStep(at70, at90) < 0.25f)
    }

    /** Rough normalised channel distance, enough to tell "same ramp" from "new colour". */
    private fun hueStep(a: Color, b: Color): Float =
        (kotlin.math.abs(a.red - b.red) + kotlin.math.abs(a.green - b.green) + kotlin.math.abs(a.blue - b.blue)) / 3f

    @Test
    fun `container text colours follow the web bands`() {
        assertEquals(Color(0xFF334155), WebColorSemantics.occupancyTextColor(0))
        assertEquals(Color(0xFF14532D), WebColorSemantics.occupancyTextColor(1))
        assertEquals(Color(0xFF78350F), WebColorSemantics.occupancyTextColor(50))
        assertEquals(Color(0xFF7F1D1D), WebColorSemantics.occupancyTextColor(100))
    }

    @Test
    fun `usage percent floors capacity at one like the web client`() {
        assertEquals(0, WebColorSemantics.usagePercent(0, 0))
        assertEquals(100, WebColorSemantics.usagePercent(5, 0))
        assertEquals(50, WebColorSemantics.usagePercent(5, 10))
        // Rounds rather than truncates, matching Math.round in the web client.
        assertEquals(93, WebColorSemantics.usagePercent(75, 81))
    }

    // ---------------------------------------------------------------- temperature

    @Test
    fun `temperature themes follow the web bands`() {
        assertEquals("deep", WebColorSemantics.temperatureTheme(-80))
        assertEquals("deep", WebColorSemantics.temperatureTheme(-40))
        assertEquals("frost", WebColorSemantics.temperatureTheme(-39))
        assertEquals("frost", WebColorSemantics.temperatureTheme(-20))
        assertEquals("frost", WebColorSemantics.temperatureTheme(-1))
        assertEquals("zero", WebColorSemantics.temperatureTheme(0))
        assertEquals("fresh", WebColorSemantics.temperatureTheme(1))
        assertEquals("fresh", WebColorSemantics.temperatureTheme(4))
    }

    @Test
    fun `temperature accents match the web palette in light theme`() {
        assertEquals(Color(0xFF4C6A9C), WebColorSemantics.temperatureAccent(-80))
        assertEquals(Color(0xFF4C6A9C), WebColorSemantics.temperatureAccent(-40))
        assertEquals(Color(0xFF6B8CAE), WebColorSemantics.temperatureAccent(-20))
        assertEquals(Color(0xFF0F7B6B), WebColorSemantics.temperatureAccent(0))
        assertEquals(Color(0xFF59A14F), WebColorSemantics.temperatureAccent(4))
        // Explicit light flag is the same as the default.
        assertEquals(Color(0xFF6B8CAE), WebColorSemantics.temperatureAccent(-20, dark = false))
    }

    @Test
    fun `temperature accents match the web palette in dark theme`() {
        assertEquals(Color(0xFF8FB0D8), WebColorSemantics.temperatureAccent(-80, dark = true))
        assertEquals(Color(0xFF9DBFE0), WebColorSemantics.temperatureAccent(-20, dark = true))
        assertEquals(Color(0xFF4FD1A5), WebColorSemantics.temperatureAccent(0, dark = true))
        assertEquals(Color(0xFF86C98A), WebColorSemantics.temperatureAccent(4, dark = true))
        // Each dark variant must differ from its light counterpart, otherwise the whole
        // dark-theme palette would be dead code.
        listOf(-80, -20, 0, 4).forEach { t ->
            assertNotEquals(
                WebColorSemantics.temperatureAccent(t, dark = false),
                WebColorSemantics.temperatureAccent(t, dark = true),
            )
        }
    }

    @Test
    fun `root palette index resolves the same colour as the folder walk`() {
        val order = rootOrder("a", "b", "c")
        val parents = parentMap("a" to null, "b" to null, "c" to null, "c1" to "c")
        // folderPaletteColor(index) must agree with folderColor(folder, ...).
        assertEquals(WebColorSemantics.folderColor("a", order, parents), WebColorSemantics.folderPaletteColor(0))
        assertEquals(WebColorSemantics.folderColor("c", order, parents), WebColorSemantics.folderPaletteColor(2))
        assertEquals(WebColorSemantics.folderColor("c1", order, parents), WebColorSemantics.folderPaletteColor(2))
        // Out of range wraps; unknown index falls back.
        assertEquals(WebColorSemantics.folderPaletteColor(0), WebColorSemantics.folderPaletteColor(16))
        assertEquals(WebColorSemantics.FolderFallback, WebColorSemantics.folderPaletteColor(-1))
    }
}
