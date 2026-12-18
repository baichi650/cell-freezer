package com.freezer.mobile.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/**
 * Corner shapes used across the app.
 *
 * Cards and rows are rounded rectangles; the only true pill in the product is the
 * tab-bar selection puck and the search field, mirroring the reference's
 * Cupertino segmented control.
 */
object FreezerShapes {
    val small = RoundedCornerShape(8.dp)
    val medium = RoundedCornerShape(14.dp)
    val large = RoundedCornerShape(18.dp)
    val xlarge = RoundedCornerShape(24.dp)

    /** Capsule for search fields and segmented controls. */
    val pill = RoundedCornerShape(percent = 50)

    /** Sheets are rounded on the top corners only. */
    val sheet = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)

    /** End-mounted position drawer; the screen-edge corners stay square. */
    val drawer = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp)
}
