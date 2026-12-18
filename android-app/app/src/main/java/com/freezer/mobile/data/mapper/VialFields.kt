package com.freezer.mobile.data.mapper

import com.freezer.mobile.core.PositionCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Field-name handling for vial records, following the server's own rules.
 *
 * Two hard constraints from the contract:
 * 1. A commit replaces the WHOLE record. Anything the client fails to echo back
 *    is deleted server-side, so the form edits a deep copy of the original
 *    [JsonObject] and unknown keys (`customFieldXYZ`) are carried through.
 * 2. Antibody fields exist under two spellings. Reads accept either, writes
 *    always use the web-client names (`host`/`clonality`/`application`/
 *    `manufacturer`/`catalogNumber`), because that is what the web UI and the
 *    historical data use.
 */
object VialFields {

    const val TYPE = "type"
    const val NAME = "name"
    const val P = "p"
    const val DATE = "date"
    const val SEQUENCE = "sequence"
    const val ENDOTOXIN_FREE = "endotoxinFree"
    const val CONCENTRATION = "concentration"
    const val PLASMID_NAME = "plasmidName"
    const val STRAIN_NAME = "strainName"
    const val REMARK = "remark"
    const val HOST = "host"
    const val CLONALITY = "clonality"
    const val APPLICATION = "application"
    const val MANUFACTURER = "manufacturer"
    const val CATALOG_NUMBER = "catalogNumber"
    const val ANTIBODY_MANUFACTURER = "antibodyManufacturer"
    const val ANTIBODY_CATALOG_NUMBER = "antibodyCatalogNumber"
    const val ANTIBODY_SPECIES = "antibodySpecies"
    const val ATTACHMENTS = "attachments"

    /** Every key the app understands; anything else is an unknown extra. */
    val knownKeys: Set<String> = setOf(
        TYPE, NAME, P, DATE, SEQUENCE, ENDOTOXIN_FREE, CONCENTRATION, PLASMID_NAME,
        STRAIN_NAME, REMARK, HOST, CLONALITY, APPLICATION, MANUFACTURER, CATALOG_NUMBER,
        ANTIBODY_MANUFACTURER, ANTIBODY_CATALOG_NUMBER, ANTIBODY_SPECIES, ATTACHMENTS,
    )

    /**
     * Keys the server itself blanks for [type], transcribed from
     * `normalize_vial_record` in `deploy-package/freezer_app.py`:
     *
     * ```python
     * if record["type"] not in ATTACHMENT_SAMPLE_TYPES:   # {"plasmid","antibody"}
     *     record["attachments"] = []
     * if record["type"] != "plasmid":
     *     record["endotoxinFree"] = ""
     *     record["concentration"] = ""
     * if record["type"] != "antibody":
     *     record["antibodyManufacturer"] = ""
     *     record["antibodyCatalogNumber"] = ""
     *     record["antibodySpecies"] = ""
     * ```
     *
     * Only those three rules exist. Keys such as `sequence`, `plasmidName`,
     * `strainName` or `p` are NOT trimmed by the server for any type, so removing
     * them here would delete data the server would have kept. Attachments are
     * handled separately by [keepsAttachments] because they are a list, not text.
     */
    fun notApplicable(type: String): Set<String> {
        val antibodyKeys = setOf(
            ANTIBODY_MANUFACTURER, ANTIBODY_CATALOG_NUMBER, ANTIBODY_SPECIES,
        )
        val plasmidKeys = setOf(ENDOTOXIN_FREE, CONCENTRATION)
        return when (type) {
            // Kept: endotoxinFree/concentration. Trimmed: the antibody aliases.
            "plasmid" -> antibodyKeys
            // Kept: the antibody aliases. Trimmed: endotoxinFree/concentration.
            "antibody" -> plasmidKeys
            // Every other type trims both groups.
            else -> plasmidKeys + antibodyKeys
        }
    }

    /** Types that keep the `attachments` list server-side. */
    private val attachmentTypes = setOf("plasmid", "antibody")

    fun keepsAttachments(type: String): Boolean = type in attachmentTypes

    // ------------------------------------------------------------ parsing

    fun text(record: JsonObject?, key: String): String =
        record?.get(key)?.let { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        }.orEmpty()

    /** First non-blank value among the two antibody spellings. */
    fun firstText(record: JsonObject?, vararg keys: String): String {
        for (key in keys) {
            val value = text(record, key)
            if (value.isNotBlank()) return value
        }
        return ""
    }

    fun type(record: JsonObject?): String = text(record, TYPE).ifBlank { "cell" }.lowercase()

    fun host(record: JsonObject?): String = firstText(record, HOST, ANTIBODY_SPECIES)

    fun manufacturer(record: JsonObject?): String = firstText(record, MANUFACTURER, ANTIBODY_MANUFACTURER)

    fun catalogNumber(record: JsonObject?): String = firstText(record, CATALOG_NUMBER, ANTIBODY_CATALOG_NUMBER)

    /**
     * Number of attachments the server would actually keep.
     *
     * `normalize_attachment_list` drops every entry without a usable `path`, so a
     * malformed list (`[{}]`, `[{"path": ""}]`) normalizes to empty. Counting raw
     * array length would make the client think such a cell has content and send a
     * `store` that the server turns into a clear.
     */
    fun attachmentsCount(record: JsonObject?): Int {
        val array = record?.get(ATTACHMENTS) as? JsonArray ?: return 0
        return array.count { entry ->
            val path = (entry as? JsonObject)?.get("path")
            (path as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotBlank() == true
        }
    }

    /**
     * `has_record_content` on the server: all-empty means "clear this cell".
     *
     * The server's order matters. `normalize_vial_record` first folds web-client
     * aliases into the antibody keys (`manufacturer`/`company`/`companyName` →
     * `antibodyManufacturer`, `catalogNumber`/`catalogNo`/`catNo`/`sku` →
     * `antibodyCatalogNumber`, `species`/`antibodySource`/`source`/
     * `antibodyStorageTemp`/`storageTemp` → `antibodySpecies`), THEN blanks the keys
     * the sample type must not carry (attachments, `endotoxinFree`+`concentration`,
     * `antibody*`), and only THEN calls `has_record_content`.
     *
     * So emptiness is type-dependent: `{type:antibody, manufacturer:CST}` is kept,
     * while `{type:cell, manufacturer:CST}` is blanked first and ends up EMPTY.
     * [notApplicable] is exactly that blanking step, so applying it here is what
     * keeps the client's "is this a clear?" decision identical to the server's.
     *
     * Getting this wrong sends a `store` the server turns into a clear, which then
     * logs a `store` row with `after = null` - the same mismatch class as the log
     * `after` bug.
     */
    fun hasContent(record: JsonObject?): Boolean {
        if (record == null) return false
        val type = type(record)
        val dropped = notApplicable(type)
        // Attachments survive only for the types that can hold them (mirrors the
        // server's `ATTACHMENT_SAMPLE_TYPES` check, which runs before the text check).
        if (!keepsAttachments(type)) return hasTextField(record, dropped)
        if (hasTextField(record, dropped)) return true
        return attachmentsCount(record) > 0
    }

    /** True when any server-counted text key is non-blank after type blanking. */
    private fun hasTextField(record: JsonObject, dropped: Set<String>): Boolean {
        // Keys the server copies into a canonical key, and that canonical key. An
        // alias only counts if its TARGET survives the type blanking.
        val canonicalGroups = listOf(
            ANTIBODY_MANUFACTURER to listOf(
                ANTIBODY_MANUFACTURER, MANUFACTURER, "company", "companyName",
            ),
            ANTIBODY_CATALOG_NUMBER to listOf(
                ANTIBODY_CATALOG_NUMBER, CATALOG_NUMBER, "catalogNo", "catNo", "sku",
            ),
            ANTIBODY_SPECIES to listOf(
                ANTIBODY_SPECIES, "species", "antibodySource", "source",
                "antibodyStorageTemp", "storageTemp",
            ),
        )
        for ((target, aliases) in canonicalGroups) {
            if (target in dropped) continue
            if (aliases.any { text(record, it).isNotBlank() }) return true
        }

        // Plain keys that the server neither folds nor rewrites.
        val plainKeys = listOf(
            NAME, P, DATE, SEQUENCE, ENDOTOXIN_FREE, CONCENTRATION,
            PLASMID_NAME, STRAIN_NAME, REMARK,
        )
        for (key in plainKeys) {
            if (key in dropped) continue
            if (text(record, key).isNotBlank()) return true
        }
        return false
    }

    /** A cell is "empty" for batch selection when it has no name and no attachment. */
    fun isEmptyCell(record: JsonObject?): Boolean {
        if (record == null) return true
        return text(record, NAME).isBlank() && attachmentsCount(record) == 0
    }

    /**
     * Applies one form submission onto a copy of the original record.
     *
     * Keys not mentioned by [form] keep their original value; keys the type does
     * not support are removed so the server never has to trim them; unknown keys
     * in [original] survive untouched.
     */
    fun merge(original: JsonObject?, type: String, form: Map<String, String>): JsonObject {
        val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        original?.forEach { (key, value) -> out[key] = value }

        out[TYPE] = JsonPrimitive(type)
        for ((key, value) in form) {
            if (key == TYPE) continue
            out[key] = JsonPrimitive(value)
        }

        notApplicable(type).forEach { out.remove(it) }

        if (keepsAttachments(type)) {
            // Preserve whatever the server already stored under attachments.
            (original?.get(ATTACHMENTS) as? JsonArray)?.let { out[ATTACHMENTS] = it }
        } else {
            out.remove(ATTACHMENTS)
        }

        // Server treats whitespace-only values as empty; drop them so the stored
        // record stays identical to what the web client would write.
        for (key in knownKeys) {
            val value = out[key]
            if (value is JsonPrimitive && value.isString && value.content.isBlank()) {
                out[key] = JsonPrimitive("")
            }
        }

        return JsonObject(out)
    }

    /** Log rows must carry `null`, not `{}`, for an emptied cell. */
    fun forLog(record: JsonObject?): JsonObject? =
        if (record == null || !hasContent(record)) null else record

    // ------------------------------------------------------------ boxes

    /** Sorts `1-1`, `1-2`, `2-1` … row-major. */
    fun sortedPositions(records: Map<String, JsonObject>): List<String> =
        records.keys.sortedWith(PositionCodec.rowMajor)

    fun occupiedCount(records: Map<String, JsonObject>): Int =
        records.values.count { !isEmptyCell(it) }

    // ------------------------------------------------------------ logs

    /**
     * Builds the `folderPath` string used by the web client: names joined by
     * ` / ` from the root down to the box's own folder.
     */
    fun folderPath(
        folderId: String,
        folders: Map<String, com.freezer.mobile.data.api.FolderDto>,
    ): String {
        val names = ArrayList<String>()
        val seen = HashSet<String>()
        var currentId: String? = folderId
        while (!currentId.isNullOrBlank() && seen.add(currentId)) {
            val folder = folders[currentId] ?: break
            names.add(folder.name.ifBlank { folder.id })
            currentId = folder.parentId
        }
        return names.asReversed().joinToString(" / ")
    }
}
