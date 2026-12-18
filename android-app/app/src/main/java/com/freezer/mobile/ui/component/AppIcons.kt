package com.freezer.mobile.ui.component

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AddBox
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.theme.LocalFreezerColors

/** One outline family, weight and optical size throughout the app. */
object AppIcons {
    val Back = Icons.AutoMirrored.Outlined.ArrowBack
    val Home = Icons.Outlined.Home
    val Search = Icons.Outlined.Search
    val Settings = Icons.Outlined.Settings
    val Folder = Icons.Outlined.Folder
    val Box = Icons.Outlined.Inventory2
    val Grid = Icons.Outlined.GridView
    val Refresh = Icons.Outlined.Refresh
    val Close = Icons.Outlined.Close

    /** Cloud upload: used for sending a backup to the Quark drive. */
    val Upload = Icons.Outlined.CloudUpload
    val Add = Icons.Outlined.Add
    /** Locked / no-access node in the folder tree. */
    val Lock = Icons.Outlined.Lock
    /** Tree row with children, currently open. */
    val ExpandMore = Icons.Outlined.ExpandMore
    /** Tree row with children, currently closed. */
    val ChevronRight = Icons.AutoMirrored.Outlined.KeyboardArrowRight
    /** New folder (drawer bottom bar). */
    val CreateFolder = Icons.Outlined.CreateNewFolder
    /** New container (drawer bottom bar). */
    val AddBox = Icons.Outlined.AddBox
    /** Selected item in a drop-down. */
    val Check = Icons.Outlined.Check
    /** Fallback avatar when the account has no display name to take an initial from. */
    val Person = Icons.Outlined.Person
}

@Composable
fun AppIcon(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalFreezerColors.current.inkSecondary,
    size: Dp = 22.dp,
) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        tint = tint,
    )
}
