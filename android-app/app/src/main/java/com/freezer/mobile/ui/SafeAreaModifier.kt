package com.freezer.mobile.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.freezer.mobile.data.prefs.SafeAreaOffset

/**
 * Adds the user's safe-area compensation to whatever space is already reserved.
 *
 * This is plain `padding`, deliberately: the compensation must be the LAST thing applied, so
 * it pushes the already-inset content further in rather than fighting `windowInsetsPadding`
 * for the same space. The two compose cleanly because they act on different layers -
 * `windowInsetsPadding` consumes the system insets and this adds a fixed amount on top.
 *
 * Applied once, around the NavHost, so it covers the login screen, the tab shell and every
 * pushed detail screen. A per-screen version would inevitably miss one, and a screen that
 * misses it is exactly the screen where a notch clips a title.
 */
@Composable
fun Modifier.safeAreaCompensation(offset: SafeAreaOffset): Modifier {
    if (offset.isDefault) return this
    val density = LocalDensity.current
    return with(density) {
        padding(
            start = offset.start.dp,
            top = offset.top.dp,
            end = offset.end.dp,
            bottom = offset.bottom.dp,
        )
    }
}
