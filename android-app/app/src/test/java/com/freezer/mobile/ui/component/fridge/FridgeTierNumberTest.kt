package com.freezer.mobile.ui.component.fridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The tier number printed on a 立式 -80 band must agree with the layer's own name.
 *
 * The badge used to show the band's POSITION, so a freezer whose layers are named 第二层 /
 * 第三层 / 第四层 was numbered 1 / 2 / 3 - the badge contradicted the name next to it, and the
 * empty lower tier stayed invisible because nothing revealed the real tier count.
 */
class FridgeTierNumberTest {

    @Test
    fun `chinese tier names are read`() {
        assertEquals(1, tierNumberInName("第一层"))
        assertEquals(2, tierNumberInName("第二层冻存架"))
        assertEquals(4, tierNumberInName("第四层(病毒 菌液库)"))
        assertEquals(10, tierNumberInName("第十层"))
        assertEquals(11, tierNumberInName("第十一层"))
        assertEquals(12, tierNumberInName("第十二层"))
    }

    @Test
    fun `arabic tier names are read`() {
        assertEquals(3, tierNumberInName("第3层"))
        assertEquals(7, tierNumberInName("第 7 层 冻存架"))
        assertEquals(12, tierNumberInName("第12层"))
    }

    @Test
    fun `names without a tier pattern yield null`() {
        // No 第…层 at all: the caller must fall back to the band's position, never to a guess.
        assertNull(tierNumberInName("三层冻存架"))
        assertNull(tierNumberInName("病毒 菌液库"))
        assertNull(tierNumberInName(""))
        assertNull(tierNumberInName("第 0 层"))
    }
}
