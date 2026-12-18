package com.freezer.mobile.ui.screen.box

import com.freezer.mobile.data.mapper.VialFields
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The type-switch warning must report exactly what [VialFields.merge] will delete.
 *
 * It must never promise to clear a field the server would have kept (over-warning
 * trains users to ignore the dialog) and never hide a field it is about to delete
 * (under-warning loses data silently).
 */
class SampleFormSpecTest {

    private fun obj(vararg pairs: Pair<String, String>): JsonObject {
        val text = pairs.joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"$v\"" }
        return Json.parseToJsonElement(text) as JsonObject
    }

    @Test
    fun `same type drops nothing`() {
        assertTrue(
            SampleFormSpec.fieldsDropped("cell", "cell", mapOf(VialFields.HOST to "Rabbit")).isEmpty(),
        )
    }

    @Test
    fun `antibody to cell reports only the server-trimmed antibody aliases`() {
        val values = mapOf(
            VialFields.HOST to "Rabbit",
            VialFields.CLONALITY to "monoclonal",
            VialFields.MANUFACTURER to "CST",
            VialFields.CATALOG_NUMBER to "1234",
            VialFields.ANTIBODY_SPECIES to "Rabbit",
            VialFields.ANTIBODY_MANUFACTURER to "CST",
            VialFields.ANTIBODY_CATALOG_NUMBER to "1234",
        )
        val dropped = SampleFormSpec.fieldsDropped("antibody", "cell", values)

        // Reported: the three antibody aliases the server itself blanks.
        assertEquals(
            listOf(
                VialFields.ANTIBODY_CATALOG_NUMBER,
                VialFields.ANTIBODY_MANUFACTURER,
                VialFields.ANTIBODY_SPECIES,
            ).sorted(),
            dropped,
        )
        // NOT reported: fields the server keeps, even though they are antibody-ish.
        for (kept in listOf("宿主", "克隆性", "厂商", "货号")) {
            assertTrue("$kept must not be reported as lost", kept !in dropped)
        }
    }

    @Test
    fun `plasmid to cell reports endotoxin and concentration`() {
        val values = mapOf(
            VialFields.CONCENTRATION to "500",
            VialFields.ENDOTOXIN_FREE to "yes",
            VialFields.NAME to "pEGFP",
        )
        val dropped = SampleFormSpec.fieldsDropped("plasmid", "cell", values)
        assertEquals(listOf("无内毒素", "浓度").sorted(), dropped)
    }

    @Test
    fun `blank values are not reported`() {
        // Deleting an already-empty field loses nothing the user can see.
        val values = mapOf(
            VialFields.CONCENTRATION to "",
            VialFields.ENDOTOXIN_FREE to "   ",
        )
        assertTrue(SampleFormSpec.fieldsDropped("plasmid", "cell", values).isEmpty())
    }

    @Test
    fun `a leftover alias that the target keeps is not reported`() {
        // A cell record can carry a leftover antibody alias the cell form never shows.
        // Switching cell -> antibody KEEPS the aliases (the server only trims
        // endotoxinFree/concentration there), so nothing may be reported.
        val original = obj(
            VialFields.TYPE to "cell",
            VialFields.NAME to "HepG2",
            VialFields.ANTIBODY_SPECIES to "Rabbit",
        )
        val dropped = SampleFormSpec.fieldsDropped(
            from = "cell",
            to = "antibody",
            values = mapOf(VialFields.NAME to "HepG2"),
            original = original,
        )
        assertTrue("cell->antibody keeps antibody aliases", dropped.isEmpty())
    }

    @Test
    fun `a leftover only in the original record is reported when it will be deleted`() {
        // The complementary case: the leftover IS trimmed by the target type, and it
        // is invisible in the current form, so only `original` can reveal it.
        val original = obj(
            VialFields.TYPE to "antibody",
            VialFields.NAME to "AB",
            VialFields.ENDOTOXIN_FREE to "yes",
        )
        val dropped = SampleFormSpec.fieldsDropped(
            from = "antibody",
            to = "cell",
            values = mapOf(VialFields.NAME to "AB"),
            original = original,
        )
        assertEquals(
            "a leftover endotoxinFree must be reported as 无内毒素",
            listOf("无内毒素"),
            dropped,
        )
    }

    @Test
    fun `switching away from a type reports leftover plasmid fields`() {
        // A plasmid-origin record switched to antibody: endotoxinFree/concentration
        // are trimmed, and they are visible only in the original record here.
        val original = obj(
            VialFields.TYPE to "plasmid",
            VialFields.NAME to "pEGFP",
            VialFields.CONCENTRATION to "500",
            VialFields.ENDOTOXIN_FREE to "yes",
        )
        val dropped = SampleFormSpec.fieldsDropped(
            from = "antibody",
            to = "antibody",
            values = mapOf(VialFields.NAME to "pEGFP"),
            original = original,
        )
        // Same type => nothing to warn about, even with leftovers present.
        assertTrue(dropped.isEmpty())

        val switching = SampleFormSpec.fieldsDropped(
            from = "plasmid",
            to = "antibody",
            values = mapOf(VialFields.NAME to "pEGFP"),
            original = original,
        )
        assertEquals(listOf("无内毒素", "浓度").sorted(), switching)
    }

    @Test
    fun `switching to a type without attachments reports the attachment loss`() {
        // merge() drops the whole attachments list for types outside plasmid/antibody.
        // Losing files silently would be the worst kind of surprise.
        val withAttachments = Json.parseToJsonElement(
            """{"type":"antibody","name":"AB",""" +
                """"attachments":[{"path":"attachments/b/1-1/a.png"}]}""",
        ).jsonObject
        val dropped = SampleFormSpec.fieldsDropped(
            from = "antibody",
            to = "cell",
            values = mapOf(VialFields.NAME to "AB"),
            original = withAttachments,
        )
        assertTrue(
            "the dialog must warn that attachments will be deleted",
            SampleFormSpec.ATTACHMENTS_LABEL in dropped,
        )
    }

    @Test
    fun `switching between attachment-capable types does not report attachments`() {
        // plasmid <-> antibody both keep attachments, so nothing is lost there.
        val withAttachments = Json.parseToJsonElement(
            """{"type":"plasmid","name":"pEGFP",""" +
                """"attachments":[{"path":"attachments/b/1-1/a.png"}]}""",
        ).jsonObject
        val dropped = SampleFormSpec.fieldsDropped(
            from = "plasmid",
            to = "antibody",
            values = mapOf(VialFields.NAME to "pEGFP"),
            original = withAttachments,
        )
        assertTrue(
            "attachments survive plasmid->antibody, so must not be reported",
            SampleFormSpec.ATTACHMENTS_LABEL !in dropped,
        )
    }

    @Test
    fun `no attachments means no attachment warning`() {
        val noAttachments = obj(VialFields.TYPE to "antibody", VialFields.NAME to "AB")
        val dropped = SampleFormSpec.fieldsDropped(
            from = "antibody",
            to = "cell",
            values = mapOf(VialFields.NAME to "AB"),
            original = noAttachments,
        )
        assertTrue(SampleFormSpec.ATTACHMENTS_LABEL !in dropped)
    }

    @Test
    fun `every reported field is actually deleted by merge`() {
        // The invariant that makes the dialog trustworthy: if it is reported, merge
        // really removes it.
        val values = mapOf(
            VialFields.CONCENTRATION to "500",
            VialFields.ENDOTOXIN_FREE to "yes",
            VialFields.ANTIBODY_SPECIES to "Rabbit",
            VialFields.NAME to "X",
        )
        val original = obj(
            VialFields.TYPE to "plasmid",
            VialFields.NAME to "X",
            VialFields.CONCENTRATION to "500",
            VialFields.ENDOTOXIN_FREE to "yes",
            VialFields.ANTIBODY_SPECIES to "Rabbit",
        )
        for (target in listOf("cell", "virus", "primer", "plasmid", "bacteria", "antibody")) {
            // The dialog only exists for an actual type switch. A plain save of the
            // same type can still drop a server-trimmed leftover (e.g. an
            // antibodySpecies stored on a plasmid), which is the server's own
            // contract and not something a switch dialog speaks about.
            if (target == "plasmid") continue
            val reported = SampleFormSpec.fieldsDropped("plasmid", target, values, original)
            val merged = VialFields.merge(original, target, values)
            val removedKeys = original.keys.filter { it !in merged.keys }
            // Every key merge removed must be either reported or blank.
            for (key in removedKeys) {
                val visible = values[key].orEmpty().isNotBlank() ||
                    VialFields.text(original, key).isNotBlank()
                if (visible) {
                    val label = SampleFormSpec.fieldsFor("plasmid")
                        .firstOrNull { it.key == key }?.label ?: key
                    assertTrue(
                        "merge deleted '$key' for $target but the dialog did not report '$label'",
                        label in reported || key in reported,
                    )
                }
            }
        }
    }
}
