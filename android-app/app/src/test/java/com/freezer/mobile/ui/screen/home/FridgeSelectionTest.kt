package com.freezer.mobile.ui.screen.home

import com.freezer.mobile.ui.component.fridge.FridgeLayout
import com.freezer.mobile.ui.component.fridge.FridgeSpec
import com.freezer.mobile.ui.component.fridge.FridgeUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Fridge selection is a SEPARATE dimension from folder selection.
 *
 * These tests pin the fallback rules that otherwise fail silently on device: after a
 * snapshot the selected fridge may have been deleted or become inaccessible, and the pager
 * must never be left pointing at a page that no longer exists.
 */
class FridgeSelectionTest {

    private fun fridge(id: String) = FridgeUi(
        id = id,
        name = id,
        spec = FridgeSpec.H80,
        layout = FridgeLayout.Drawers(emptyList()),
    )

    @Test
    fun `empty list yields no selection so the workspace falls back to folders`() {
        assertNull(resolveFridgeSelection("a", emptyList()))
        assertNull(resolveFridgeSelection(null, emptyList()))
    }

    @Test
    fun `an existing selection is kept`() {
        val fridges = listOf(fridge("a"), fridge("b"))
        assertEquals("b", resolveFridgeSelection("b", fridges))
    }

    @Test
    fun `a deleted fridge falls back to the first`() {
        val fridges = listOf(fridge("a"), fridge("b"))
        assertEquals("a", resolveFridgeSelection("gone", fridges))
    }

    @Test
    fun `a null selection picks the first fridge`() {
        val fridges = listOf(fridge("a"), fridge("b"))
        assertEquals("a", resolveFridgeSelection(null, fridges))
    }

    @Test
    fun `losing access to the only fridge clears the selection`() {
        // The fridge list shrank to empty because its folder became invisible.
        assertNull(resolveFridgeSelection("a", emptyList()))
    }

    @Test
    fun `selection survives a reorder`() {
        val reordered = listOf(fridge("b"), fridge("a"))
        assertEquals("a", resolveFridgeSelection("a", reordered))
    }
}
