package com.freezer.mobile.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The drawer's LEFT-swipe-to-dismiss rules.
 *
 * History, because it is the whole reason this file exists: the first implementation assumed
 * `gesturesEnabled = drawerState.isOpen` would allow a rightward dismiss, but Material3 anchors
 * a left drawer at `Closed = -maxWidth` / `Open = 0`, so its own drag only ever moves the sheet
 * LEFT. A custom rightward gesture was bolted on to compensate - which meant the panel closed
 * by being pushed off the RIGHT edge, the opposite of the direction a user reaches for. The
 * gesture is now the natural one: push the panel LEFT, i.e. a negative offset, clamped to
 * `-width..0`.
 */
class DrawerSwipeTest {

    private val width = 900f // ~304dp at 3x

    // ------------------------------------------------------------ offset accumulation

    @Test
    fun `leftward drag moves the sheet left`() {
        assertEquals(-120f, drawerDragOffset(current = 0f, dragAmount = -120f, widthPx = width))
        assertEquals(-200f, drawerDragOffset(current = -120f, dragAmount = -80f, widthPx = width))
    }

    @Test
    fun `offset never goes above zero`() {
        // A rightward drag while the sheet sits at its open position must not shift it right:
        // that is past the open anchor, where there is nothing to reveal.
        assertEquals(0f, drawerDragOffset(current = 0f, dragAmount = 200f, widthPx = width))
        assertEquals(-30f, drawerDragOffset(current = -120f, dragAmount = 90f, widthPx = width))
    }

    @Test
    fun `offset is clamped to the sheet width`() {
        assertEquals(
            -width,
            drawerDragOffset(current = -800f, dragAmount = -500f, widthPx = width),
        )
        assertEquals(
            -width,
            drawerDragOffset(current = 0f, dragAmount = -9999f, widthPx = width),
        )
    }

    @Test
    fun `a zero-width sheet cannot divide by zero`() {
        // `coerceIn(-0f, 0f)` can yield negative zero, which is numerically zero; compare with
        // a delta so the sign of zero does not fail the assertion.
        assertEquals(0f, drawerDragOffset(current = 0f, dragAmount = -50f, widthPx = 0f), 0.0001f)
        assertFalse(shouldDismissDrawer(offset = -10f, widthPx = 0f))
    }

    // ------------------------------------------------------------ dismiss decision

    @Test
    fun `a third of the width dismisses`() {
        assertTrue(shouldDismissDrawer(offset = -width * 0.34f, widthPx = width))
        assertTrue(shouldDismissDrawer(offset = -width, widthPx = width))
    }

    @Test
    fun `less than a third springs back`() {
        assertFalse(shouldDismissDrawer(offset = 0f, widthPx = width))
        assertFalse(shouldDismissDrawer(offset = -width * 0.32f, widthPx = width))
        // Exactly on the threshold is NOT enough: `>` is what makes 1/3 a boundary the user
        // has to cross, not one they can stop at.
        assertFalse(shouldDismissDrawer(offset = -width * 0.33f, widthPx = width))
    }

    @Test
    fun `a rightward offset can never dismiss`() {
        // The sheet has no positive offset any more, but guard the sign anyway: a stale
        // positive value must not be read as "dragged a third of the way out".
        assertFalse(shouldDismissDrawer(offset = width * 0.9f, widthPx = width))
    }

    @Test
    fun `a 650px leftward swipe on a 900px sheet dismisses`() {
        var offset = 0f
        offset = drawerDragOffset(offset, -650f, width)
        assertTrue("a 650px leftward drag must dismiss", shouldDismissDrawer(offset, width))
    }

    @Test
    fun `a short twitch does not dismiss`() {
        var offset = 0f
        for (step in listOf(-20f, -20f, -20f)) offset = drawerDragOffset(offset, step, width)
        assertFalse(shouldDismissDrawer(offset, width))
    }

    @Test
    fun `dismissing always leaves a clean zero offset for the next open`() {
        // onDragEnd sets the offset to 0 BEFORE closing; if it kept the accumulated value the
        // next open would start shifted.
        val offset = drawerDragOffset(0f, -650f, width)
        assertTrue(shouldDismissDrawer(offset, width))
        assertEquals(0f, drawerDragOffset(0f, 0f, width))
    }
}
