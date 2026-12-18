package com.freezer.mobile.data.mapper

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Record handling rules that the server contract makes load-bearing.
 *
 * Every assertion here corresponds to a measured server behaviour (see
 * ANDROID_APP_IMPLEMENTATION.md §4.5 and tests/probe_*.py).
 */
class VialFieldsTest {

    private fun obj(vararg pairs: Pair<String, String>) = buildJsonObject {
        pairs.forEach { (k, v) -> put(k, v) }
    }

    @Test
    fun `unknown fields survive a rename`() {
        val original = obj(
            "type" to "antibody",
            "name" to "AB1",
            "remark" to "keepme",
            "host" to "Rabbit",
            "manufacturer" to "CST",
            "catalogNumber" to "1234",
            "customFieldXYZ" to "survives",
        )
        val merged = VialFields.merge(original, "antibody", mapOf(
            VialFields.NAME to "AB1-renamed",
            VialFields.REMARK to "keepme",
            VialFields.HOST to "Rabbit",
            VialFields.MANUFACTURER to "CST",
            VialFields.CATALOG_NUMBER to "1234",
        ))
        assertEquals("AB1-renamed", VialFields.text(merged, VialFields.NAME))
        assertEquals("keepme", VialFields.text(merged, VialFields.REMARK))
        assertEquals("Rabbit", VialFields.text(merged, VialFields.HOST))
        assertEquals("CST", VialFields.text(merged, VialFields.MANUFACTURER))
        assertEquals("1234", VialFields.text(merged, VialFields.CATALOG_NUMBER))
        // The unknown key is the whole point of storing raw JSON.
        assertEquals("survives", VialFields.text(merged, "customFieldXYZ"))
    }

    @Test
    fun `submit never shrinks to a delta`() {
        val original = obj(
            "type" to "cell", "name" to "HepG2", "p" to "P3",
            "date" to "2026-03-01", "remark" to "note",
        )
        // The form only changed the name; every other key must still be present.
        val merged = VialFields.merge(original, "cell", mapOf(VialFields.NAME to "HepG2-2"))
        assertEquals("HepG2-2", VialFields.text(merged, VialFields.NAME))
        assertEquals("P3", VialFields.text(merged, VialFields.P))
        assertEquals("2026-03-01", VialFields.text(merged, VialFields.DATE))
        assertEquals("note", VialFields.text(merged, VialFields.REMARK))
    }

    @Test
    fun `type switch only removes what the server itself trims`() {
        // The server blanks exactly three groups and nothing else:
        //   attachments  -> only plasmid/antibody keep them
        //   endotoxinFree/concentration -> only plasmid keeps them
        //   antibody* aliases -> only antibody keeps them
        // It never trims host/clonality/application/manufacturer/catalogNumber,
        // so the client must not remove those either.
        val antibody = obj(
            "type" to "antibody", "name" to "AB1",
            "host" to "Rabbit", "clonality" to "monoclonal",
            "application" to "WB", "manufacturer" to "CST", "catalogNumber" to "1",
            "antibodySpecies" to "Rabbit", "antibodyManufacturer" to "CST",
        )
        val merged = VialFields.merge(antibody, "cell", mapOf(VialFields.NAME to "AB1"))
        assertEquals("cell", VialFields.text(merged, VialFields.TYPE))

        // Trimmed by the server -> removed by the client.
        for (key in listOf(
            VialFields.ANTIBODY_MANUFACTURER,
            VialFields.ANTIBODY_CATALOG_NUMBER,
            VialFields.ANTIBODY_SPECIES,
        )) {
            assertFalse("$key is server-trimmed for a cell", merged.containsKey(key))
        }

        // NOT trimmed by the server -> the client must keep them.
        for (key in listOf(
            VialFields.HOST, VialFields.CLONALITY, VialFields.APPLICATION,
            VialFields.MANUFACTURER, VialFields.CATALOG_NUMBER,
        )) {
            assertEquals(
                "client must not delete $key: the server keeps it for a cell",
                VialFields.text(antibody, key),
                VialFields.text(merged, key),
            )
        }
    }

    @Test
    fun `non-relevant fields the server preserves are not silently deleted`() {
        // Regression guard for the returning delta bug: these keys look
        // type-mismatched but `normalize_vial_record` keeps them for every type.
        val original = buildJsonObject {
            put(VialFields.TYPE, "cell")
            put(VialFields.NAME, "HepG2")
            put(VialFields.SEQUENCE, "ACGT")
            put(VialFields.PLASMID_NAME, "pEGFP")
            put(VialFields.STRAIN_NAME, "DH5a")
            put(VialFields.P, "P3")
            put(VialFields.DATE, "2026-03-01")
            put("customFieldXYZ", "survives")
        }
        for (targetType in listOf("cell", "virus", "primer", "plasmid", "bacteria", "antibody")) {
            val merged = VialFields.merge(original, targetType, mapOf(VialFields.NAME to "HepG2"))
            for (key in listOf(
                VialFields.SEQUENCE, VialFields.PLASMID_NAME, VialFields.STRAIN_NAME,
                VialFields.P, VialFields.DATE, "customFieldXYZ",
            )) {
                assertEquals(
                    "$key must survive a switch to $targetType (server keeps it)",
                    VialFields.text(original, key),
                    VialFields.text(merged, key),
                )
            }
        }
    }

    @Test
    fun `plasmid keeps its own fields and only drops antibody aliases`() {
        val merged = VialFields.merge(null, "plasmid", mapOf(
            VialFields.NAME to "pEGFP",
            VialFields.CONCENTRATION to "500",
            VialFields.ENDOTOXIN_FREE to "yes",
            VialFields.P to "P3",
            VialFields.DATE to "2026-01-01",
            VialFields.ANTIBODY_SPECIES to "Rabbit",
        ))
        // Plasmid-specific fields are kept (the server keeps them too).
        assertEquals("500", VialFields.text(merged, VialFields.CONCENTRATION))
        assertEquals("yes", VialFields.text(merged, VialFields.ENDOTOXIN_FREE))
        // `p`/`date` are NOT server-trimmed for plasmid, so they survive.
        assertEquals("P3", VialFields.text(merged, VialFields.P))
        assertEquals("2026-01-01", VialFields.text(merged, VialFields.DATE))
        // The antibody aliases are the only thing removed here.
        assertFalse(merged.containsKey(VialFields.ANTIBODY_SPECIES))
    }

    @Test
    fun `antibody reads both spellings and writes the web names`() {
        // Historical data may carry only the server spelling.
        val serverNamed = buildJsonObject {
            put("type", "antibody")
            put("name", "AB2")
            put("antibodySpecies", "Mouse")
            put("antibodyManufacturer", "Abcam")
            put("antibodyCatalogNumber", "ab123")
        }
        assertEquals("Mouse", VialFields.host(serverNamed))
        assertEquals("Abcam", VialFields.manufacturer(serverNamed))
        assertEquals("ab123", VialFields.catalogNumber(serverNamed))

        val merged = VialFields.merge(serverNamed, "antibody", mapOf(
            VialFields.NAME to "AB2",
            VialFields.HOST to "Mouse",
            VialFields.MANUFACTURER to "Abcam",
            VialFields.CATALOG_NUMBER to "ab123",
        ))
        // Writes must use the web-client names.
        assertEquals("Mouse", VialFields.text(merged, VialFields.HOST))
        assertEquals("Abcam", VialFields.text(merged, VialFields.MANUFACTURER))
        assertEquals("ab123", VialFields.text(merged, VialFields.CATALOG_NUMBER))
    }

    @Test
    fun `web names win over server names when both exist`() {
        val both = buildJsonObject {
            put(VialFields.HOST, "Rabbit")
            put(VialFields.ANTIBODY_SPECIES, "Mouse")
        }
        assertEquals("Rabbit", VialFields.host(both))
    }

    @Test
    fun `has content mirrors the server rule`() {
        assertFalse(VialFields.hasContent(null))
        assertFalse(VialFields.hasContent(buildJsonObject { }))
        assertFalse(VialFields.hasContent(obj("type" to "cell", "name" to "  ")))
        assertTrue(VialFields.hasContent(obj("name" to "X")))
        assertTrue(VialFields.hasContent(obj("remark" to "note")))
        assertTrue(VialFields.hasContent(obj("sequence" to "ACGT")))
    }

    @Test
    fun `an antibody record with only web-named fields is not empty`() {
        // normalize_vial_record folds manufacturer/catalogNumber (and synonyms) into
        // the antibody* keys, and antibody is one of the types that KEEPS them, so
        // the server stores such a record. The client must agree or it would send a
        // `clear` that silently deletes it.
        assertTrue(
            "antibody + manufacturer is content",
            VialFields.hasContent(obj("type" to "antibody", "manufacturer" to "CST")),
        )
        assertTrue(
            "antibody + catalogNumber is content",
            VialFields.hasContent(obj("type" to "antibody", "catalogNumber" to "1234")),
        )
        assertTrue(
            "the company synonym folds too",
            VialFields.hasContent(obj("type" to "antibody", "company" to "CST")),
        )
        assertTrue(
            "the sku synonym folds too",
            VialFields.hasContent(obj("type" to "antibody", "sku" to "1234")),
        )
        assertTrue(VialFields.hasContent(obj("type" to "antibody", "antibodyManufacturer" to "CST")))
    }

    @Test
    fun `the same alias on a non-antibody type IS empty, because the server blanks it`() {
        // Measured against the real server: `{type:cell, manufacturer:CST}` is stored
        // as an EMPTY cell, because normalize_vial_record blanks antibody* before
        // has_record_content runs. Treating it as content would make the client send
        // a `store` that the server turns into a clear.
        for (type in listOf("cell", "virus", "primer", "plasmid", "bacteria")) {
            assertFalse(
                "$type + manufacturer must count as empty",
                VialFields.hasContent(obj("type" to type, "manufacturer" to "CST")),
            )
            assertFalse(
                "$type + catalogNumber must count as empty",
                VialFields.hasContent(obj("type" to type, "catalogNumber" to "1234")),
            )
        }
    }

    @Test
    fun `plasmid-only fields count as content only for plasmid`() {
        // concentration/endotoxinFree are blanked for every type except plasmid.
        assertTrue(
            "plasmid + concentration is content",
            VialFields.hasContent(obj("type" to "plasmid", "concentration" to "500")),
        )
        assertTrue(
            "plasmid + endotoxinFree is content",
            VialFields.hasContent(obj("type" to "plasmid", "endotoxinFree" to "yes")),
        )
        assertFalse(
            "cell + concentration is empty server-side",
            VialFields.hasContent(obj("type" to "cell", "concentration" to "500")),
        )
        assertFalse(
            "antibody + endotoxinFree is empty server-side",
            VialFields.hasContent(obj("type" to "antibody", "endotoxinFree" to "yes")),
        )
    }

    @Test
    fun `fields the server neither folds nor lists do not count as content`() {
        // host/clonality/application are kept by normalize_vial_record but are NOT in
        // the server's has_record_content list, so a record with only those is empty
        // server-side. The client must agree, or it would refuse a legitimate clear.
        for (key in listOf(VialFields.HOST, VialFields.CLONALITY, VialFields.APPLICATION)) {
            assertFalse(
                "$key alone must count as empty, matching the server",
                VialFields.hasContent(obj("type" to "antibody", key to "x")),
            )
        }
    }

    @Test
    fun `malformed attachment entries do not count as content`() {
        // normalize_attachment_list drops entries without a usable `path`, so the
        // server sees an empty attachment list. Counting raw array length would make
        // the client send a `store` the server turns into a clear.
        fun recordWith(json: String): JsonObject =
            Json.parseToJsonElement(
                """{"type":"antibody","name":"AB","attachments":$json}""",
            ).jsonObject

        assertEquals(0, VialFields.attachmentsCount(recordWith("""[{}]""")))
        assertEquals(0, VialFields.attachmentsCount(recordWith("""[{"path":""}]""")))
        assertEquals(0, VialFields.attachmentsCount(recordWith("""[{"path":"  "}]""")))
        assertEquals(1, VialFields.attachmentsCount(recordWith("""[{"path":"attachments/b/1-1/a.png"}]""")))

        // And the emptiness decision follows the same normalization: a name-less
        // record whose only attachments are malformed is empty.
        for (json in listOf("""[{}]""", """[{"path":""}]""")) {
            val record = Json.parseToJsonElement(
                """{"type":"antibody","attachments":$json}""",
            ).jsonObject
            assertFalse(
                "only malformed attachments ($json) must count as empty",
                VialFields.hasContent(record),
            )
        }
    }

    @Test
    fun `empty cell means no name and no attachment`() {
        assertTrue(VialFields.isEmptyCell(null))
        assertTrue(VialFields.isEmptyCell(buildJsonObject { }))
        // A record with only a remark still has no name, so it counts as empty for
        // batch-selection purposes (the server treats it as a non-sample too).
        assertTrue(VialFields.isEmptyCell(obj("type" to "cell", "remark" to "note")))
        assertFalse(VialFields.isEmptyCell(obj("name" to "HepG2")))
    }

    @Test
    fun `a record with only attachments is NOT an empty cell`() {
        // Regression guard: the batch selector and the occupancy map must use the
        // same predicate as the list. Offering an attachment-only cell as "empty"
        // would let a batch put overwrite it and silently drop the attachment.
        val attachmentOnly = Json.parseToJsonElement(
            """{"type":"antibody","attachments":[{"path":"attachments/b/1-1/a.png"}]}""",
        ).jsonObject
        assertFalse(VialFields.isEmptyCell(attachmentOnly))
        // It also counts as content for the server, so it is never auto-cleared.
        assertTrue(VialFields.hasContent(attachmentOnly))
    }

    @Test
    fun `log rows use null for an emptied cell`() {
        assertNull(VialFields.forLog(null))
        assertNull(VialFields.forLog(buildJsonObject { }))
        assertNotNull(VialFields.forLog(obj("name" to "X")))
    }

    @Test
    fun `attachments are preserved only for plasmid and antibody`() {
        val withAttachments = Json.parseToJsonElement(
            """{"type":"antibody","name":"AB","attachments":[{"path":"attachments/b/1-1/a.png"}]}""",
        ).jsonObject
        assertEquals(1, VialFields.attachmentsCount(withAttachments))

        val asAntibody = VialFields.merge(withAttachments, "antibody", mapOf(VialFields.NAME to "AB"))
        assertEquals(1, VialFields.attachmentsCount(asAntibody))

        // Switching to a type that cannot hold attachments drops them, matching the
        // server's own trim.
        val asCell = VialFields.merge(withAttachments, "cell", mapOf(VialFields.NAME to "AB"))
        assertFalse(asCell.containsKey(VialFields.ATTACHMENTS))
    }

    @Test
    fun `folder path joins ancestors with a slash`() {
        val folders = mapOf(
            "root" to com.freezer.mobile.data.api.FolderDto(id = "root", name = "液氮区", parentId = null),
            "rack" to com.freezer.mobile.data.api.FolderDto(id = "rack", name = "架A", parentId = "root"),
        )
        assertEquals("液氮区 / 架A", VialFields.folderPath("rack", folders))
        assertEquals("", VialFields.folderPath("", folders))
    }

    @Test
    fun `notApplicable lists exactly the server trimming contract`() {
        val antibodyAliases = setOf(
            VialFields.ANTIBODY_MANUFACTURER,
            VialFields.ANTIBODY_CATALOG_NUMBER,
            VialFields.ANTIBODY_SPECIES,
        )
        val plasmidFields = setOf(VialFields.ENDOTOXIN_FREE, VialFields.CONCENTRATION)

        // normalize_vial_record blanks endotoxinFree/concentration unless plasmid.
        assertEquals(antibodyAliases, VialFields.notApplicable("plasmid"))

        // ... and blanks the antibody aliases unless antibody.
        assertEquals(plasmidFields, VialFields.notApplicable("antibody"))

        // Every other type blanks both groups, and nothing more.
        for (type in listOf("cell", "virus", "primer", "bacteria", "unknown")) {
            assertEquals(
                "type $type must trim only the two server-trimmed groups",
                plasmidFields + antibodyAliases,
                VialFields.notApplicable(type),
            )
        }

        // Guard the specific regression: these must never appear in the set.
        val forbidden = setOf(
            VialFields.SEQUENCE, VialFields.PLASMID_NAME, VialFields.STRAIN_NAME,
            VialFields.P, VialFields.DATE, VialFields.REMARK, VialFields.NAME,
            VialFields.HOST, VialFields.CLONALITY, VialFields.APPLICATION,
            VialFields.MANUFACTURER, VialFields.CATALOG_NUMBER,
        )
        for (type in listOf("cell", "virus", "primer", "plasmid", "bacteria", "antibody")) {
            val trimmed = VialFields.notApplicable(type)
            assertTrue(
                "type $type trims server-preserved keys: ${trimmed intersect forbidden}",
                (trimmed intersect forbidden).isEmpty(),
            )
        }
    }

    @Test
    fun `positions sort row major`() {
        val records: Map<String, JsonObject> = mapOf(
            "2-1" to buildJsonObject { },
            "1-10" to buildJsonObject { },
            "1-2" to buildJsonObject { },
        )
        assertEquals(listOf("1-2", "1-10", "2-1"), VialFields.sortedPositions(records))
    }
}
