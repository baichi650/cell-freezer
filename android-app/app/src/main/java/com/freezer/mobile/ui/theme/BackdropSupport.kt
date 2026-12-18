package com.freezer.mobile.ui.theme

import android.os.Build

/**
 * Effect availability, matching what the library's own catalog app does.
 *
 * The reference implementation (`glass-demo/`, and the library's `LiquidButton`) simply
 * checks the API level and draws; it does NOT probe the renderer at runtime. An earlier
 * revision of this file tried to detect a broken RenderEffect backend by rendering a
 * test bitmap - that probe returned false on this emulator even though the effects work
 * fine there, so every pane silently took the opaque fallback path and the whole
 * migration looked like "grey slabs". Trusting the API level is both simpler and
 * correct here.
 */
object BackdropSupport {

    /** Set true to force the opaque fallback (diagnosing renderer crashes). */
    const val FORCE_FALLBACK: Boolean = false

    /**
     * Blur needs RenderEffect (API 31); the lens/refraction shader needs AGSL (API 33).
     * Below 33 the panes fall back to blur-only, which still looks like glass.
     */
    val refractionAvailable: Boolean
        get() = !FORCE_FALLBACK && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    val blurAvailable: Boolean
        get() = !FORCE_FALLBACK && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    val apiLevel: Int get() = Build.VERSION.SDK_INT
}
