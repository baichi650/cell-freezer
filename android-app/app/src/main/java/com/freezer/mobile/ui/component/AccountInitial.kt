package com.freezer.mobile.ui.component

/**
 * One-character avatar text: the first code POINT of the display name, else the username.
 *
 * Shared by the top bar's account circle and the account / user-list screens so the same
 * person never renders two different initials.
 *
 * `take(1)` would split a surrogate pair (an emoji display name becomes two broken halves), so
 * the first code point is taken instead and upper-cased for the Latin case only.
 */
fun accountInitialOf(displayName: String, username: String): String {
    val source = displayName.trim().ifBlank { username.trim() }
    if (source.isEmpty()) return ""
    val first = source.codePointAt(0)
    return String(Character.toChars(first)).uppercase()
}
