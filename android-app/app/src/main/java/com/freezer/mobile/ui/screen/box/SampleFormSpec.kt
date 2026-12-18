package com.freezer.mobile.ui.screen.box

import com.freezer.mobile.data.mapper.VialFields
import kotlinx.serialization.json.JsonObject

/**
 * A form field row in the sample editor.
 *
 * [key] is the server-side JSON key; keeping it next to the label is what makes
 * the "never submit a delta" rule enforceable - the form always knows which
 * original keys it owns.
 */
data class FormField(
    val key: String,
    val label: String,
    val placeholder: String = "",
    val multiline: Boolean = false,
)

/**
 * Which fields a sample type shows, mirroring the authoritative table in
 * ANDROID_APP_IMPLEMENTATION.md §10.2. Primary fields are always visible;
 * secondary ones live in the collapsible "更多字段" pane.
 */
object SampleFormSpec {

    val typeOrder = listOf("cell", "virus", "primer", "plasmid", "bacteria", "antibody")

    fun primaryFields(type: String): List<FormField> = when (type) {
        "cell", "virus" -> listOf(
            FormField(VialFields.NAME, "名称", "例如 HepG2"),
            FormField(VialFields.P, "代次", "例如 P3"),
            FormField(VialFields.DATE, "冻存日期", "2026-03-01"),
            FormField(VialFields.REMARK, "备注", "传代情况、冻存位置…", multiline = true),
        )

        "primer" -> listOf(
            FormField(VialFields.NAME, "名称", "例如 GAPDH-F"),
            FormField(VialFields.SEQUENCE, "序列", "ACGT…", multiline = true),
            FormField(VialFields.DATE, "日期", "2026-03-01"),
            FormField(VialFields.REMARK, "备注", "", multiline = true),
        )

        "plasmid" -> listOf(
            FormField(VialFields.NAME, "名称", "例如 pEGFP-N1"),
            FormField(VialFields.REMARK, "备注", "", multiline = true),
        )

        "bacteria" -> listOf(
            FormField(VialFields.NAME, "名称", "例如 DH5α"),
            FormField(VialFields.PLASMID_NAME, "质粒名", ""),
            FormField(VialFields.STRAIN_NAME, "菌株", ""),
            FormField(VialFields.DATE, "日期", "2026-03-01"),
            FormField(VialFields.REMARK, "备注", "", multiline = true),
        )

        "antibody" -> listOf(
            FormField(VialFields.NAME, "名称", "例如 Anti-GAPDH"),
            FormField(VialFields.MANUFACTURER, "厂商", "例如 CST"),
            FormField(VialFields.CATALOG_NUMBER, "货号", "例如 5174"),
            FormField(VialFields.DATE, "日期", "2026-03-01"),
            FormField(VialFields.REMARK, "备注", "", multiline = true),
        )

        else -> listOf(FormField(VialFields.NAME, "名称"))
    }

    fun secondaryFields(type: String): List<FormField> = when (type) {
        "plasmid" -> listOf(
            FormField(VialFields.ENDOTOXIN_FREE, "无内毒素", "是 / 否"),
            FormField(VialFields.CONCENTRATION, "浓度", "例如 500 ng/µL"),
        )

        "antibody" -> listOf(
            FormField(VialFields.HOST, "宿主", "例如 Rabbit"),
            FormField(VialFields.CLONALITY, "克隆性", "单抗 / 多抗"),
            FormField(VialFields.APPLICATION, "应用", "WB / IHC / IF"),
        )

        else -> emptyList()
    }

    fun fieldsFor(type: String): List<FormField> = primaryFields(type) + secondaryFields(type)

    /**
     * Initial form values from a raw record.
     *
     * Antibody reads fall back across the two server spellings (§4.5 pit 5) but
     * writes always use the web names.
     */
    fun initialValues(record: JsonObject?, type: String): Map<String, String> {
        val values = LinkedHashMap<String, String>()
        for (field in fieldsFor(type)) {
            values[field.key] = when (field.key) {
                VialFields.HOST -> VialFields.host(record)
                VialFields.MANUFACTURER -> VialFields.manufacturer(record)
                VialFields.CATALOG_NUMBER -> VialFields.catalogNumber(record)
                else -> VialFields.text(record, field.key)
            }
        }
        return values
    }

    /**
     * Fields/values the switch from [from] to [to] will actually remove from the
     * submitted JSON, driven by [VialFields.notApplicable] plus the attachment rule,
     * so the dialog can never promise to keep something [VialFields.merge] deletes.
     *
     * A field counts as "will be lost" when:
     *  - the form has a non-blank value for it ([values]), or
     *  - the original record carries a non-blank value for it ([original]) even
     *    though the current type's form does not show it.
     *
     * Attachments are reported as one row: [VialFields.merge] drops the whole list
     * when the target type cannot hold it, and silently losing files would be worse
     * than losing a text field.
     */
    fun fieldsDropped(
        from: String,
        to: String,
        values: Map<String, String>,
        original: JsonObject? = null,
    ): List<String> {
        if (from == to) return emptyList()
        // Look labels up across every type, not just the source one: a leftover
        // `endotoxinFree` on an antibody record still deserves the name 无内毒素
        // rather than a raw JSON key in the dialog.
        val labels = typeOrder
            .flatMap { fieldsFor(it) }
            .associate { it.key to it.label }
        val dropped = VialFields.notApplicable(to)
            .filter { key ->
                values[key].orEmpty().isNotBlank() || VialFields.text(original, key).isNotBlank()
            }
            .map { key -> labels[key] ?: key }
            .toMutableList()

        // merge() removes the attachments list for any type outside plasmid/antibody.
        if (!VialFields.keepsAttachments(to) && VialFields.attachmentsCount(original) > 0) {
            dropped.add(ATTACHMENTS_LABEL)
        }

        return dropped.sorted()
    }

    /** Label used for the attachments row in the type-switch warning. */
    const val ATTACHMENTS_LABEL = "附件"
}
