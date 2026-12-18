package com.freezer.mobile.ui.component.box

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three-level naming rules.
 *
 * The point of these tests is the property that matters in the lab: **two different samples
 * must never end up with the same short form**. A pretty abbreviation that collides is worse
 * than a longer one, because a well would silently claim to be the wrong sample.
 */
class SampleNameResolverTest {

    @Test
    fun `a shared group prefix disappears from the short and medium forms`() {
        val resolver = SampleNameResolver.of(
            listOf("Adisimian-HFB 2e6", "Adisimian-Δ24 EGFP"),
        )
        val hfb = resolver.resolve("Adisimian-HFB 2e6")
        assertEquals("HFB", hfb.short)
        assertEquals("HFB 2e6", hfb.medium)
        assertEquals("Adisimian-HFB 2e6", hfb.full)

        val d24 = resolver.resolve("Adisimian-Δ24 EGFP")
        assertEquals("Δ24", d24.short)
        assertEquals("Δ24 EGFP", d24.medium)
        assertEquals("Adisimian-Δ24 EGFP", d24.full)
    }

    @Test
    fun `a name alone keeps its prefix in the medium form`() {
        // With a single name there is no group evidence that "Adisimian" is redundant, so
        // only the SHORT form is abbreviated.
        val resolver = SampleNameResolver.of(listOf("Adisimian-EGFP"))
        val name = resolver.resolve("Adisimian-EGFP")
        assertEquals("EGFP", name.short)
        assertEquals("Adisimian EGFP", name.medium)
        assertEquals("Adisimian-EGFP", name.full)
    }

    @Test
    fun `inside a group the prefixed variant gets the abbreviated head`() {
        val resolver = SampleNameResolver.of(listOf("Adisimian-EGFP", "Adisimian-HFB"))
        // Prefix removed, one token left, so the medium form re-introduces the head as `Ad-`.
        assertEquals("Ad-EGFP", resolver.resolve("Adisimian-EGFP").medium)
        assertEquals("Ad-HFB", resolver.resolve("Adisimian-HFB").medium)
    }

    @Test
    fun `mixed latin-CJK token keeps the latin core`() {
        val resolver = SampleNameResolver.of(listOf("pcd513 fap慢病毒"))
        val name = resolver.resolve("pcd513 fap慢病毒")
        assertEquals("FAP", name.short)
        assertEquals("pcd513 fap慢病毒", name.medium)
    }

    @Test
    fun `chinese names shorten to their leading characters`() {
        // The real backup's LN2 samples.
        val resolver = SampleNameResolver.of(listOf("病毒种子", "黑猩猩腺病毒", "张慧梨菌液-1"))
        assertEquals("病毒种子", resolver.resolve("病毒种子").short)
        assertEquals("黑猩猩腺", resolver.resolve("黑猩猩腺病毒").short)
        // The trailing -1 is an index, not the name: it must not become the short form.
        assertEquals("张慧梨菌", resolver.resolve("张慧梨菌液-1").short)
        assertEquals("张慧梨菌液 1", resolver.resolve("张慧梨菌液-1").medium)
    }

    @Test
    fun `colliding shorts are widened instead of merged`() {
        val resolver = SampleNameResolver.of(listOf("张慧梨菌液-1", "张慧梨菌液-2"))
        val one = resolver.resolve("张慧梨菌液-1")
        val two = resolver.resolve("张慧梨菌液-2")
        assertNotEquals(one.short, two.short)
        assertEquals("张慧梨菌液 1", one.short)
        assertEquals("张慧梨菌液 2", two.short)
        // The full names are untouched, so a write-back still sends the original.
        assertEquals("张慧梨菌液-1", one.full)
    }

    @Test
    fun `a real tie falls back to a stable index`() {
        // Two stored names that reduce to exactly the same tokens: no rule can separate
        // them, so a stable number is appended instead of showing the same label twice.
        val resolver = SampleNameResolver.of(listOf("HFB-2e6", "HFB 2e6"))
        val first = resolver.resolve("HFB-2e6").short
        val second = resolver.resolve("HFB 2e6").short
        assertNotEquals(first, second)
        assertTrue(first.startsWith("HFB"))
        assertTrue(first.endsWith("#1") || first.endsWith("#2"))
        assertTrue(second.endsWith("#1") || second.endsWith("#2"))
    }

    @Test
    fun `a custom short name always wins`() {
        val resolver = SampleNameResolver.of(
            names = listOf("Adisimian-HFB 2e6", "Adisimian-Δ24 EGFP"),
            custom = mapOf("Adisimian-HFB 2e6" to "HFB♯"),
        )
        assertEquals("HFB♯", resolver.resolve("Adisimian-HFB 2e6").short)
    }

    @Test
    fun `quantities stay in the medium form because they distinguish batches`() {
        val resolver = SampleNameResolver.of(listOf("Adisimian-HFB 2e6", "Adisimian-HFB 1e7"))
        // One virus at two concentrations: the short form alone would be identical, so the
        // two are widened to the medium form and stay distinguishable.
        assertEquals("HFB 2e6", resolver.resolve("Adisimian-HFB 2e6").short)
        assertEquals("HFB 1e7", resolver.resolve("Adisimian-HFB 1e7").short)
        assertEquals("HFB 2e6", resolver.resolve("Adisimian-HFB 2e6").medium)
    }

    @Test
    fun `unknown and empty names degrade to themselves`() {
        val resolver = SampleNameResolver.of(listOf("HFB"))
        // A name the resolver never saw is returned unchanged rather than guessed at.
        assertEquals("something else", resolver.resolve("something else").short)
        assertEquals("something else", resolver.resolve("something else").full)
        assertEquals("HFB", resolver.resolve("HFB").short)
        assertEquals(0, fitLabelChars("", 40f, 10f))
    }

    @Test
    fun `display name picks the level`() {
        val sample = SampleDisplayName(full = "Adisimian-HFB 2e6", medium = "HFB 2e6", short = "HFB")
        assertEquals("HFB", resolveDisplayName(sample, SemanticZoomLevel.COMPACT))
        assertEquals("HFB 2e6", resolveDisplayName(sample, SemanticZoomLevel.MEDIUM))
        assertEquals("Adisimian-HFB 2e6", resolveDisplayName(sample, SemanticZoomLevel.DETAIL))
    }

    @Test
    fun `blank short forms fall back to the full name so a well is never empty`() {
        val sample = SampleDisplayName(full = "病毒种子", medium = "", short = "")
        assertEquals("病毒种子", resolveDisplayName(sample, SemanticZoomLevel.COMPACT))
        assertEquals("病毒种子", resolveDisplayName(sample, SemanticZoomLevel.MEDIUM))
    }
}
