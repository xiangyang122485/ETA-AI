package io.github.mangi.eta.ui.model

import io.github.mangi.eta.agent.memory.MemoryResourceType
import io.github.mangi.eta.data.model.ReasoningEffort

internal sealed interface AgentHomeAction {
    data object LoadEarlierMessages : AgentHomeAction
    data class HistoryViewportChanged(val atLatest: Boolean) : AgentHomeAction
    data object RetryConversationLoad : AgentHomeAction
    data object CompactContext : AgentHomeAction
    data class ReasoningEffortChanged(val effort: ReasoningEffort) : AgentHomeAction
    data class ModelSelected(val modelId: String) : AgentHomeAction
    data class ContextSourceSelected(val descriptor: io.github.mangi.eta.plugin.ContextSourceDescriptor?) : AgentHomeAction
    data class WorkflowSelected(val workflowKey: String?) : AgentHomeAction
    /**
     * [draftWasCleared] 表示提交方已经清掉了自己那份正文（只有聊天输入框是这种情况）。
     * 被拒绝时只有这一路才把正文写回输入框，替别人发的那一路不能覆盖用户正在框里打的草稿。
     */
    data class InsertDraftText(val text: String) : AgentHomeAction
    data class SubmitMessage(val text: String, val draftWasCleared: Boolean = false) : AgentHomeAction
    data class InterruptAndSubmitMessage(val text: String, val draftWasCleared: Boolean = false) : AgentHomeAction
    data class SteerQueuedMessage(val id: String) : AgentHomeAction
    data class GuideQueuedMessage(val id: String) : AgentHomeAction
    data class QueueQueuedMessage(val id: String) : AgentHomeAction
    data class RecallQueuedMessage(val id: String, val currentDraftText: String) : AgentHomeAction
    data class RemoveQueuedMessage(val id: String) : AgentHomeAction
    data object StopRun : AgentHomeAction
    data class ImageAttached(val uri: String) : AgentHomeAction
    data class RemoveImage(val id: String) : AgentHomeAction
    data class FilesAttached(val uris: List<String>) : AgentHomeAction
    data class FolderAttached(val uri: String) : AgentHomeAction
    data class FilePathAttached(val path: String) : AgentHomeAction
    data class RemoveFileReference(val id: String) : AgentHomeAction
    data class EditMessage(val id: String) : AgentHomeAction
    data object CancelMessageEdit : AgentHomeAction
    data class DeleteMessage(val id: String) : AgentHomeAction
    data class RegenerateMessage(val id: String) : AgentHomeAction
    data class BranchConversation(val conversationId: String, val messageId: String) : AgentHomeAction
    data class SelectReplyCandidate(val id: String, val index: Int) : AgentHomeAction
    data object OpenTools : AgentHomeAction
    data object OpenSkills : AgentHomeAction
    data object OpenPermissions : AgentHomeAction
    data object OpenSystemEnhance : AgentHomeAction
    data object OpenSettings : AgentHomeAction
    data object OpenBrowser : AgentHomeAction
    data object ExpandRunTrace : AgentHomeAction
}

sealed interface PermissionHealthAction {
    data class OpenItemAction(val itemId: String) : PermissionHealthAction
    data object NavigateBack : PermissionHealthAction
}

sealed interface AgentToolsAction {
    data object OpenEnhancements : AgentToolsAction
    data object OpenPermissions : AgentToolsAction
    data object NavigateBack : AgentToolsAction
    data object OpenBrowser : AgentToolsAction
    data object OpenWebToolsSettings : AgentToolsAction
    data object OpenImageGenSettings : AgentToolsAction
    data object OpenVideoGenSettings : AgentToolsAction
    data object OpenAudioGenSettings : AgentToolsAction
}

sealed interface AgentSkillsAction {
    data object NavigateBack : AgentSkillsAction
    data object OpenSkillMarket : AgentSkillsAction
    data class ImportZip(val uri: String) : AgentSkillsAction
    data object ConfirmZipReplacement : AgentSkillsAction
    data object CancelZipReplacement : AgentSkillsAction
    data object DismissNotice : AgentSkillsAction
    data class ToggleSkill(val skillId: String, val enabled: Boolean) : AgentSkillsAction
    data class DeleteSkill(val skillId: String) : AgentSkillsAction
    data class ReinstallBuiltin(val skillId: String) : AgentSkillsAction
}

sealed interface AgentSystemEnhanceAction {
    data object NavigateBack : AgentSystemEnhanceAction
    data object RequestRoot : AgentSystemEnhanceAction
    data object RefreshRoot : AgentSystemEnhanceAction
    data class ToggleAdb(val enabled: Boolean) : AgentSystemEnhanceAction
    data object ReconnectAdb : AgentSystemEnhanceAction
    data class PairAdb(val code: String) : AgentSystemEnhanceAction
}

internal sealed interface AgentMemoryAction {
    data object NavigateBack : AgentMemoryAction
    data class ToggleEnabled(val enabled: Boolean) : AgentMemoryAction
    data class SetPluginKey(val key: String) : AgentMemoryAction
    data class DraftChanged(val content: String) : AgentMemoryAction
    data object Save : AgentMemoryAction
    data object Clear : AgentMemoryAction
    data object DismissNotice : AgentMemoryAction
    data class AddResource(
        val reason: String,
        val type: MemoryResourceType,
        /** 图片/文件走 content:// 或 file://；链接为空。 */
        val uri: String?,
        /** 仅链接类型使用，已由界面去掉首尾空白。 */
        val link: String?,
        val title: String? = null,
    ) : AgentMemoryAction
    data class ConfirmResource(val id: String) : AgentMemoryAction
    data class IgnoreResource(val id: String) : AgentMemoryAction
    data class RemoveResource(val id: String) : AgentMemoryAction
}

sealed interface AgentEvolutionAction {
    data object NavigateBack : AgentEvolutionAction
    data object Refresh : AgentEvolutionAction
    data class ToggleEnabled(val enabled: Boolean) : AgentEvolutionAction
    data class ToggleSuggestion(val enabled: Boolean) : AgentEvolutionAction
    data class Adopt(val suggestionId: String) : AgentEvolutionAction
    data class Dismiss(val suggestionId: String) : AgentEvolutionAction
    data class RevokeLesson(val lessonId: String) : AgentEvolutionAction
    data object DismissNotice : AgentEvolutionAction
}
