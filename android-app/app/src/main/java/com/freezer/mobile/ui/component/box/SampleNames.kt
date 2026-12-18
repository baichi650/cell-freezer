package com.freezer.mobile.ui.component.box

/**
 * The three writings of one sample name, computed once per box.
 *
 * `full` is the stored name - never invented, so the detail view and any write-back still
 * show exactly what the server holds.
 */
data class SampleDisplayName(
    val full: String,
    val medium: String,
    val short: String,
)

/** The text actually drawn for [level]. */
fun resolveDisplayName(sample: SampleDisplayName, level: SemanticZoomLevel): String = when (level) {
    SemanticZoomLevel.COMPACT -> sample.short
    SemanticZoomLevel.MEDIUM -> sample.medium
    SemanticZoomLevel.DETAIL -> sample.full
}.ifBlank { sample.full }

/**
 * What a well can show at a given level.
 *
 * Taken from the request's table: the font grows only a little (10/11/12sp) while the well
 * grows a lot, so a well that gets bigger shows MORE text instead of the same text bigger.
 */
data class WellLabelStyle(
    val fontSizeSp: Float,
    val lineHeightSp: Float,
    val maxLines: Int,
    val paddingDp: Float,
    val cornerDp: Float,
)

fun wellLabelStyle(level: SemanticZoomLevel): WellLabelStyle = when (level) {
    SemanticZoomLevel.COMPACT -> WellLabelStyle(
        fontSizeSp = 10f,
        lineHeightSp = 12f,
        maxLines = 1,
        paddingDp = 2f,
        cornerDp = 4f,
    )

    SemanticZoomLevel.MEDIUM -> WellLabelStyle(
        fontSizeSp = 11f,
        lineHeightSp = 13f,
        maxLines = 2,
        paddingDp = 3f,
        cornerDp = 4f,
    )

    SemanticZoomLevel.DETAIL -> WellLabelStyle(
        fontSizeSp = 12f,
        lineHeightSp = 14f,
        maxLines = 2,
        // The pre-zoom grid padded wells by 1dp; the detail level keeps that look.
        paddingDp = 1f,
        cornerDp = 4f,
    )
}

/**
 * Rough width of one character in ems: CJK glyphs fill the em, Latin ones average ~0.58.
 *
 * Deliberately an ESTIMATE rather than a `TextMeasurer` pass: the map has up to 81 wells and
 * the well size changes on every pinch frame, so measuring 81 strings per frame would cost
 * more than it is worth. The estimate only decides how many characters to keep, and every
 * label is ellipsised anyway, so being one character off is invisible.
 */
private fun charEms(cp: Int): Float = when {
    cp in 0x2E80..0x9FFF || cp in 0xF900..0xFAFF -> 1.0f
    cp in 0xFF00..0xFFEF -> 1.0f
    cp in 0x0391..0x03C9 -> 0.75f // Greek letters (Δ, α ...) are wide
    else -> 0.58f
}

/**
 * Longest prefix of [text] that fits in [availableDp] at [fontSizeSp].
 *
 * Returns at least one character so a well is never silently blank, and stops at CJK-set
 * boundaries only in the sense that it never splits a surrogate pair.
 */
fun fitLabelChars(text: String, availableDp: Float, fontSizeSp: Float): Int {
    if (text.isEmpty()) return 0
    if (availableDp <= 0f || fontSizeSp <= 0f) return 1
    var used = 0f
    var count = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val ems = charEms(cp)
        val next = used + ems * fontSizeSp
        if (next > availableDp) break
        used = next
        count += if (Character.charCount(cp) == 2) 2 else 1
        i += Character.charCount(cp)
    }
    return count.coerceAtLeast(1).coerceAtMost(text.length)
}

/**
 * Builds the three-level names for every sample of ONE box.
 *
 * The rules, in the order the request lists them:
 *
 * 1. a user-supplied short name always wins ([custom]);
 * 2. tokens that EVERY name in the box shares are dropped from the short and medium forms -
 *    that is what removes a group prefix like `Adisimian-` without hard-coding it;
 * 3. the most distinctive token (the last one that is not a bare quantity) becomes the short
 *    form, and quantities such as `2e6` are kept in the medium form;
 * 4. nothing that distinguishes two names is thrown away: if two names would collapse onto
 *    the same short form, both are widened, and only a real tie falls back to a stable
 *    `#n` suffix;
 * 5. Chinese names are handled by the same path - a CJK-only token is shortened by taking
 *    its first few characters rather than by inventing Latin initials.
 *
 * Everything is a pure function of the box's own name list, so it is unit-tested directly.
 */
class SampleNameResolver private constructor(
    private val byFull: Map<String, SampleDisplayName>,
) {
    fun resolve(full: String): SampleDisplayName =
        byFull[full] ?: SampleDisplayName(full = full, medium = full, short = full)

    companion object {
        /** Bare concentration/quantity tokens: dropped from the SHORT form only. */
        private val QUANTITY = Regex("""^(\d+([.,]\d+)?[eE][+-]?\d+|\d+([.,]\d+)?%|\d+([.,]\d+)?u?[mM])$""")

        /** Separators that split a biological name into meaningful tokens. */
        private val SEPARATOR = Regex("""[\s\-_/·,;|+]+""")

        /** The ASCII/Latin run inside a mixed token, e.g. `fap` in `fap慢病毒`. */
        private val LATIN_RUN = Regex("""[A-Za-z][A-Za-z0-9]*""")

        private val CJK = Regex("""[\u2E80-\u9FFF\uF900-\uFAFF]""")

        fun of(
            names: Collection<String>,
            custom: Map<String, String> = emptyMap(),
        ): SampleNameResolver {
            val distinct = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (distinct.isEmpty()) return SampleNameResolver(emptyMap())

            val tokenLists = distinct.associateWith { tokenize(it) }
            // Trim the group prefix back until every name still has something meaningful
            // left. `张慧梨菌液-1` + `张慧梨菌液-2` share `张慧梨菌液`, but removing it would
            // leave nothing but the index `1`/`2` - and an index is not a name.
            var prefix = sharedPrefix(tokenLists.values)
            while (prefix.isNotEmpty() &&
                distinct.any { full ->
                    val rest = tokenLists.getValue(full).drop(prefix.size)
                    rest.none(::isMeaningful)
                }
            ) {
                prefix = prefix.dropLast(1)
            }

            val candidates = distinct.associateWith { full ->
                val tokens = tokenLists.getValue(full)
                val rest = if (tokens.size > prefix.size) tokens.drop(prefix.size) else tokens
                val short = custom[full]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: shorten(rest)
                val medium = mediumOf(rest, prefix, short)
                Triple(full, medium, short)
            }

            // Widening pass: a short form must not be shared by two different samples.
            val byShort = candidates.values.groupBy { it.third }
            val adjusted = candidates.mapValues { (full, triple) ->
                val (_, medium, short) = triple
                if (byShort.getValue(short).size <= 1) {
                    triple
                } else {
                    // Widen to the medium form first; only a real tie gets a number.
                    Triple(full, medium, if (medium.isNotBlank() && medium != short) medium else short)
                }
            }

            val stillClashing = adjusted.values.groupBy { it.third }.filterValues { it.size > 1 }
            val numbered = if (stillClashing.isEmpty()) {
                adjusted
            } else {
                val ordered = distinct.sorted()
                adjusted.mapValues { (full, triple) ->
                    val (_, medium, short) = triple
                    if (stillClashing.containsKey(short)) {
                        val index = ordered.indexOf(full) + 1
                        Triple(full, medium, "$short#$index")
                    } else {
                        triple
                    }
                }
            }

            return SampleNameResolver(
                numbered.mapValues { (full, triple) ->
                    SampleDisplayName(full = full, medium = triple.second, short = triple.third)
                },
            )
        }

        private fun tokenize(name: String): List<String> =
            name.split(SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }

        /**
         * Longest token prefix shared by every name, positionally.
         *
         * Only removed when at least one token survives for EVERY name - otherwise a box
         * holding `Adisimian-EGFP` and `EGFP` would end up with an empty name for one of them.
         */
        private fun sharedPrefix(lists: Collection<List<String>>): List<String> {
            if (lists.size < 2) return emptyList()
            val shortest = lists.minOf { it.size }
            if (shortest <= 1) return emptyList()
            var n = 0
            while (n < shortest - 1) {
                val token = lists.first()[n]
                if (lists.all { it[n].equals(token, ignoreCase = true) }) n++ else break
            }
            return if (n == 0) emptyList() else lists.first().take(n)
        }

        /** A token that can stand alone as a sample name: not a quantity, not an index. */
        private fun isMeaningful(token: String): Boolean =
            !QUANTITY.matches(token) && !token.all { it.isDigit() }

        /** The most distinctive token, shortened for a 30-40dp well. */
        private fun shorten(tokens: List<String>): String {
            // Bare integers are POSITION/INDEX suffixes in this data (`张慧梨菌液-1`), not
            // names: using one as the core would label a well "1". They stay in the medium
            // form, where they are exactly what tells two clones apart.
            val meaningful = tokens.filter(::isMeaningful)
            // A token carrying a number (Δ24, SW480) or non-ASCII text (fap慢病毒) identifies
            // the construct, while a bare acronym (EGFP) is the payload marker. Prefer the
            // identifying one when both are present, as in the request's `Δ24 EGFP` row.
            val preferred = meaningful.lastOrNull { token ->
                token.any { it.isDigit() } || token.any { it.code > 127 }
            }
            val core = preferred ?: meaningful.lastOrNull() ?: tokens.lastOrNull() ?: return ""
            return abbreviate(core)
        }

        /** `张慧梨菌液` -> `张慧梨菌`, `fap慢病毒` -> `FAP`, `HFB` -> `HFB`. */

        private fun abbreviate(token: String): String {
            val latin = LATIN_RUN.findAll(token).maxByOrNull { it.value.length }?.value
            if (latin != null) {
                // `fap` -> FAP, `Egfp` -> EGFP, `pcd513` -> PCD513 (kept whole: it is the ID)
                return latin.uppercase()
            }
            if (CJK.containsMatchIn(token)) {
                // No Latin core: keep the leading characters, which is where the
                // distinguishing part of a Chinese sample name lives.
                return token.take(4)
            }
            return token.take(6)
        }

        /**
         * One-line-ish expanded form: the prefix-free tokens, quantities included.
         *
         * When a prefix was removed and nothing but the short form is left, the prefix is
         * re-introduced in abbreviated form (`Adisimian` -> `Ad-`), which is exactly the
         * `Ad-EGFP` step between `EGFP` and `Adisimian-EGFP`.
         */
        private fun mediumOf(rest: List<String>, prefix: List<String>, short: String): String {
            val joined = rest.joinToString(" ")
            if (joined.isNotBlank() && joined != short) return joined
            val head = prefix.firstOrNull()?.let(::prefixAbbreviation)
            return if (head.isNullOrBlank()) joined.ifBlank { short } else "$head-$short"
        }

        /** `Adisimian` -> `Ad`, `pcd513` -> `pcd`, `SW480` -> `SW`. */
        private fun prefixAbbreviation(prefix: String): String {
            val letters = prefix.takeWhile { it.isLetter() || it.isDigit() }
            if (letters.length <= 2) return letters
            val head = letters.take(1)
            val lower = letters.drop(1).takeWhile { it.isLowerCase() }
            return head + lower.take(1)
        }
    }
}
