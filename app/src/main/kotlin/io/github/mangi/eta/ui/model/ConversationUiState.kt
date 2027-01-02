package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable

@Immutable
data class ConversationPaneUiState(
    val conversations: List<ConversationSummaryUi>,
    val selectedConversationId: String?,
    val searchQuery: String,
    val projects: List<ProjectSummaryUi> = emptyList(),
    val activeProjectId: String? = null,
    val proactiveDispatches: List<ProactiveDispatchUi> = emptyList(),
    val onOpenProactiveDispatch: (ProactiveDispatchUi) -> Unit = {},
    val onDismissProactiveDispatch: (String) -> Unit = {},
)

@Immutable
data class ProjectSummaryUi(
    val id: String,
    val name: String,
    val workingDirLabel: String? = null,
    val hasInstructions: Boolean = false,
    val conversationCount: Int = 0,
)

@Immutable
data class ConversationSummaryUi(
    val id: String,
    val title: String,
    val preview: String,
    val timeLabel: String,
    val updatedAtMillis: Long = 0L,
    val mode: ConversationModeUi,
    val isPinned: Boolean = false,
    val isActiveRun: Boolean = false,
    val runStatus: String? = null,
    val characterName: String? = null,
    val characterAvatarPath: String? = null,
    val roleId: String? = null,
    val roleName: String? = null,
    val roleEmoji: String? = null,
    val projectId: String? = null,
    val projectName: String? = null,
) {
    val isRoleConversation: Boolean
        get() = roleId != null || characterName != null

    /** 角色对话的展示名：角色库角色取清单名，角色扮演取角色卡名。 */
    val roleDisplayName: String?
        get() = roleName ?: characterName
}

/** 顶栏展示的角色身份徽标。 */
@Immutable
data class RoleChatBadgeUi(
    val name: String,
    val emoji: String? = null,
)

@Immutable
enum class ConversationModeUi {
    Chat,
    PhoneAgent,
    Terminal,
    Automation,
}
