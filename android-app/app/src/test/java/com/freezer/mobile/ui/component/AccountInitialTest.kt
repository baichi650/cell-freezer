package com.freezer.mobile.ui.component

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The avatar initial is the app's only visual identity signal for the signed-in account, so
 * the fallback chain and the "never crash on an empty account" guarantee are pinned here.
 */
class AccountInitialTest {

    @Test
    fun `display name wins and is upper cased`() {
        assertEquals("A", accountInitialOf(displayName = "alice", username = "a.wong"))
        assertEquals("张", accountInitialOf(displayName = "张三", username = "zhangsan"))
    }

    @Test
    fun `a blank display name falls back to the username`() {
        assertEquals("B", accountInitialOf(displayName = "   ", username = "bob"))
        assertEquals("B", accountInitialOf(displayName = "", username = "bob"))
    }

    @Test
    fun `nothing at all renders an empty string instead of throwing`() {
        assertEquals("", accountInitialOf(displayName = "", username = ""))
        assertEquals("", accountInitialOf(displayName = "  ", username = "\t"))
    }

    @Test
    fun `an emoji display name keeps the whole code point`() {
        // `take(1)` would split this surrogate pair and render a replacement glyph.
        val initial = accountInitialOf(displayName = "🍎实验室", username = "lab")
        assertEquals("🍎", initial)
        assertEquals(1, initial.codePointCount(0, initial.length))
    }

    @Test
    fun `leading whitespace is trimmed before taking the first character`() {
        assertEquals("C", accountInitialOf(displayName = "  carol", username = "x"))
    }
}
