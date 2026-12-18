package com.freezer.mobile.core

/**
 * Vial positions are 1-based `row-col` keys: `1-1`, `9-12`.
 *
 * The server stores `vials` under exactly these keys; `rowLabels`/`colLabels`
 * are display-only and never take part in the key. `A1` is a UI label produced
 * by [rowLabel]/[colLabel] and must never be submitted or cached.
 */
object PositionCodec {

    fun toKey(row: Int, col: Int): String = "$row-$col"

    /**
     * Parses `row-col`; returns null for anything malformed.
     *
     * `toIntOrNull` rather than `toInt`: the regex accepts arbitrarily long digit
     * runs, so a corrupt server key like `"99999999999-1"` would otherwise throw
     * `NumberFormatException` from inside composition and take the process down.
     */
    fun parse(pos: String): Pair<Int, Int>? =
        Regex("""^(\d{1,9})-(\d{1,9})$""").matchEntire(pos)?.let {
            val row = it.groupValues[1].toIntOrNull() ?: return null
            val col = it.groupValues[2].toIntOrNull() ?: return null
            row to col
        }

    fun rowIndex(pos: String): Int = parse(pos)?.first ?: Int.MAX_VALUE

    fun colIndex(pos: String): Int = parse(pos)?.second ?: Int.MAX_VALUE

    /** Row-major comparator used by the grid and every position list. */
    val rowMajor: Comparator<String> = compareBy<String>({ rowIndex(it) }, { colIndex(it) })

    fun rowLabel(labels: List<String>?, row: Int): String =
        labels?.getOrNull(row - 1)?.takeIf { it.isNotBlank() } ?: excelColumn(row)

    fun colLabel(labels: List<String>?, col: Int): String =
        labels?.getOrNull(col - 1)?.takeIf { it.isNotBlank() } ?: col.toString()

    /** Display label such as `A1`; falls back to the raw key when unparsable. */
    fun display(pos: String, rowLabels: List<String>?, colLabels: List<String>?): String {
        val (row, col) = parse(pos) ?: return pos
        return rowLabel(rowLabels, row) + colLabel(colLabels, col)
    }

    private fun excelColumn(n: Int): String {
        var value = n
        var text = ""
        while (value > 0) {
            val remainder = (value - 1) % 26
            text = ('A' + remainder) + text
            value = (value - 1) / 26
        }
        return text
    }
}
