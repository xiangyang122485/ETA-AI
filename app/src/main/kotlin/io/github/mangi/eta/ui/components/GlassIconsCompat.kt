package io.github.mangi.eta.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.ui.graphics.vector.ImageVector
import top.yukonga.miuix.kmp.icon.MiuixIcons

/** 旧版 Miuix Glass 图标迁移到当前符号/材料图标后的兼容命名空间。 */
internal object GlassIconsCompat {
    val Add: ImageVector get() = Icons.Rounded.Add
    val ChevronBackward: ImageVector get() = Icons.Rounded.ChevronLeft
    val ChevronForward: ImageVector get() = Icons.Rounded.ChevronRight
    val Close: ImageVector get() = Icons.Rounded.Close
    val Computer: ImageVector get() = Icons.Rounded.Computer
    val Copy: ImageVector get() = Icons.Rounded.ContentCopy
    val Download: ImageVector get() = Icons.Rounded.Download
    val File: ImageVector get() = Icons.Rounded.Description
    val More: ImageVector get() = Icons.Rounded.MoreVert
    val Ok: ImageVector get() = Icons.Rounded.Check
    val Refresh: ImageVector get() = Icons.Rounded.Refresh
    val Search: ImageVector get() = Icons.Rounded.Search
    val SecurityStatus: ImageVector get() = Icons.Rounded.Security
    val SettingsFill: ImageVector get() = Icons.Rounded.Settings
    val VolumeOff: ImageVector get() = Icons.Rounded.VolumeOff
    val VolumeUp: ImageVector get() = Icons.Rounded.VolumeUp
}

