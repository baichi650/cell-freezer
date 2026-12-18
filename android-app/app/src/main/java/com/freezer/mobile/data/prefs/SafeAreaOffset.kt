package com.freezer.mobile.data.prefs

/**
 * User compensation added ON TOP of the system's safe-area insets, in dp.
 *
 * ```
 *   final = system inset + user offset
 * ```
 *
 * Why additive and not an override: the system inset is measured by the platform and is
 * correct on almost every device. The failure this feature exists for is the opposite one -
 * an OEM that reports too little (a notch the framework does not know about, or a curved edge
 * that eats the first character of a title). Overriding would then have to replace a value
 * that is mostly right; adding only ever nudges it.
 *
 * It is also the only direction offered: negative compensation would let the user slide
 * content under the cutout, which is a data-entry hazard in a lab app (a hidden row is a
 * hidden sample). The ranges below are therefore 0..n.
 */
data class SafeAreaOffset(
    val top: Int = 0,
    val bottom: Int = 0,
    val start: Int = 0,
    val end: Int = 0,
) {
    /** True when nothing has been compensated for, i.e. the system layout is untouched. */
    val isDefault: Boolean
        get() = top == 0 && bottom == 0 && start == 0 && end == 0

    /** Which sides differ from 0, for the summary line. */
    val changedSides: List<String>
        get() = buildList {
            if (top != 0) add("上 ${top}dp")
            if (bottom != 0) add("下 ${bottom}dp")
            if (start != 0) add("左 ${start}dp")
            if (end != 0) add("右 ${end}dp")
        }

    /** Clamps every side into the range the UI offers. Applied on write, not just on read. */
    fun clamped(): SafeAreaOffset = SafeAreaOffset(
        top = top.coerceIn(0, MAX_VERTICAL),
        bottom = bottom.coerceIn(0, MAX_VERTICAL),
        start = start.coerceIn(0, MAX_HORIZONTAL),
        end = end.coerceIn(0, MAX_HORIZONTAL),
    )

    companion object {
        /**
         * Upper bounds, chosen from what the compensation is FOR.
         *
         * A real status bar is 24–48dp; 48dp of extra top space therefore doubles the worst
         * case instead of pushing the header off screen. Horizontal is tighter because the
         * content gutter is already 20dp - 32dp is more than the whole gutter, so the slider
         * covers every realistic "the notch clips my text" case without making a phone
         * unusable at the maximum.
         */
        const val MAX_VERTICAL = 48
        const val MAX_HORIZONTAL = 32
    }
}
