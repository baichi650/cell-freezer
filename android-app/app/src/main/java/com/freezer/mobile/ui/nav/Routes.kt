package com.freezer.mobile.ui.nav

import android.net.Uri

/** Typed routes for Navigation-Compose; ids are URL-encoded by the builders. */
object Routes {
    const val SETUP = "setup"
    const val LOGIN = "login"
    const val HOME = "home"
    const val SEARCH = "search"

    /**
     * The account screen.
     *
     * Replaces the old SETTINGS route as the entry point of the gear that used to sit in the
     * top bar: identity, password, personalisation, backup (admin) and user administration
     * (admin) are all rows there. SETTINGS is kept as an alias because the personalisation
     * rows still live in `SettingsScreen` (exactly one source of truth) and the account
     * screen pushes it.
     */
    const val ACCOUNT = "account"
    const val SETTINGS = "settings"

    /** Admin console: user list, roles, enable/disable, password reset. */
    const val ADMIN_USERS = "account/admin/users"

    /** Admin console: the GLOBAL permission table (applies to every non-admin account). */
    const val ADMIN_PERMISSIONS = "account/admin/permissions"

    // Admin console: server database backups. Admin role only, like every other admin route:
    // the `_require_admin()` guard, not a permission flag. (Note: never write a bare
    // "<slash><asterisk>" sequence inside a Kotlin comment - block comments NEST, so it would
    // open a second, unclosed comment and swallow the rest of the file.)

    const val ADMIN_BACKUP = "account/admin/backup"

    const val FOLDER = "folder/{folderId}"
    const val BOX = "box/{boxId}?pos={pos}"

    fun folder(folderId: String): String = "folder/${Uri.encode(folderId)}"

    fun box(boxId: String, pos: String? = null): String =
        "box/${Uri.encode(boxId)}" + if (pos.isNullOrBlank()) "" else "?pos=${Uri.encode(pos)}"

    fun folderId(arg: String?): String = arg.orEmpty()

    fun boxId(arg: String?): String = arg.orEmpty()
}
