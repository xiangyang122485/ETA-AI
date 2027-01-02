package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable

internal const val LOCAL_NETWORK_PERMISSION_ITEM_ID = "local_network"
internal const val NOTES_CLI_PERMISSION_ITEM_ID = "notes_cli"
internal const val HEALTH_CONNECT_PERMISSION_ITEM_ID = "health_connect"
internal const val AUTOSTART_PERMISSION_ITEM_ID = "autostart"
internal const val TERMUX_PERMISSION_ITEM_ID = "termux"

@Immutable
data class PermissionHealthUiState(
    val items: List<PermissionHealthItemUi>,
)

@Immutable
enum class PermissionGroupUi {
    Core,
    Data,
    Advanced,
}

@Immutable
data class PermissionHealthItemUi(
    val id: String,
    val title: String,
    val summary: String,
    val status: PermissionStatusUi,
    val primaryActionLabel: String?,
    val group: PermissionGroupUi = PermissionGroupUi.Core,
)

@Immutable
enum class PermissionStatusUi {
    Available,
    Missing,
    Warning,
    Disabled,
}
