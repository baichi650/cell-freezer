package com.freezer.mobile.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freezer.mobile.data.prefs.SettingsStore
import com.freezer.mobile.ui.theme.LocalFreezerType

/**
 * 中文 / English switch for the DYNAMIC-LABEL language.
 *
 * Three states would be noise here - the header of a login screen is not the place to explain
 * "follow the system" - so tapping either chip sets an explicit choice. 设置 → 显示 offers the
 * system-following option for anyone who wants it.
 *
 * Styled for the dark login backdrop: a translucent pill with the active choice filled, which
 * reads on a photograph without needing the app's surface colours.
 */
@Composable
fun LanguageSwitch(
    setting: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val type = LocalFreezerType.current
    // "system" resolves to Chinese for display purposes: it is the app's own default and the
    // chip must show something.
    val active = if (setting == SettingsStore.LANG_EN) SettingsStore.LANG_EN else SettingsStore.LANG_ZH

    Row(
        modifier = modifier
            .background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(14.dp))
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(SettingsStore.LANG_ZH to "中文", SettingsStore.LANG_EN to "EN").forEach { (code, label) ->
            val selected = code == active
            Text(
                text = label,
                style = type.caption,
                fontWeight = if (selected) FontWeight.W600 else FontWeight.W400,
                color = if (selected) Color(0xFF0B2340) else Color.White.copy(alpha = 0.82f),
                modifier = Modifier
                    .background(
                        if (selected) Color.White else Color.Transparent,
                        RoundedCornerShape(12.dp),
                    )
                    .clickable { onChange(code) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}
