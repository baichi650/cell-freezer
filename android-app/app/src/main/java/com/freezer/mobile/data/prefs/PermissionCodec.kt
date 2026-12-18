package com.freezer.mobile.data.prefs

/**
 * The permission map ⇄ stored JSON string codec.
 *
 * Kept as a pure top-level object (no Android, no DataStore) for three reasons:
 *  - the badge/gating tests can exercise it on the JVM;
 *  - `SettingsStore` needs no kotlinx-serialization wiring for one flat map;
 *  - a malformed stored value must degrade to "no grants" instead of throwing during session
 *    restore, where an exception would present as "signed out for no reason".
 *
 * The server owns the KEY SET (`DEFAULT_PERMISSIONS` in freezer_app.py), so unknown keys are
 * preserved verbatim: a switch added server-side must survive a round trip rather than be
 * dropped by an older build.
 */
object PermissionCodec {

    /** `{key:bool}` as compact JSON; blank keys are skipped. */
    fun encode(permissions: Map<String, Boolean>): String =
        permissions.entries
            .filter { it.key.isNotBlank() }
            .joinToString(prefix = "{", postfix = "}", separator = ",") { (key, granted) ->
                "\"${key.replace("\\", "\\\\").replace("\"", "\\\"")}\":$granted"
            }

    /**
     * Parses what [encode] wrote. Anything unparsable yields an EMPTY map - never a partial
     * guess and never an exception.
     */
    fun decode(raw: String): Map<String, Boolean> {
        val text = raw.trim()
        if (text.length < 2 || !text.startsWith("{") || !text.endsWith("}")) return emptyMap()
        val body = text.substring(1, text.length - 1).trim()
        if (body.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Boolean>()
        for (entry in body.split(',')) {
            val pair = entry.split(':', limit = 2)
            if (pair.size != 2) continue
            val key = pair[0].trim().trim('"')
            if (key.isEmpty()) continue
            // A non-boolean value is not a grant; skipping it is the safe reading (the server
            // rejects string grants for the same reason).
            when (pair[1].trim().lowercase()) {
                "true" -> out[key] = true
                "false" -> out[key] = false
            }
        }
        return out
    }
}
