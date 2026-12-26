package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable
import io.github.mangi.eta.agent.memory.MemoryArchiveStore
import io.github.mangi.eta.agent.memory.MemoryResourceType
import io.github.mangi.eta.data.repository.AgentMemoryStore

@Immutable
internal data class MemoryResourceUi(
    val id: String,
    val type: MemoryResourceType,
    val title: String,
    val reason: String,
    val link: String?,
    val pending: Boolean,
    val missing: Boolean,
    val sizeBytes: Long?,
    val createdAtMillis: Long,
)

@Immutable
internal data class AgentMemoryUiState(
    val enabled: Boolean = true,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val draft: String = "",
    val savedContent: String = "",
    val draftBytes: Int = 0,
    val maxBytes: Int = AgentMemoryStore.MAX_FILE_BYTES,
    val coreBudgetChars: Int = 8_000,
    val notice: String? = null,
    /** 本页读到磁盘内容时的那份 revision；空串表示这一轮没读到过内容。 */
    val loadedRevision: String = "",
    /** 已确认磁盘在编辑期间变过：下一次保存整份替换，不再比对 revision。 */
    val overwriteArmed: Boolean = false,
    val resources: List<MemoryResourceUi> = emptyList(),
    val pendingResources: List<MemoryResourceUi> = emptyList(),
    val resourceBytes: Long = 0,
    val resourceLimitBytes: Long = MemoryArchiveStore.MAX_TOTAL_RESOURCE_BYTES,
    val resourcesLoading: Boolean = false,
    val memoryPluginKey: String = "",
) {
    val hasUnsavedChanges: Boolean get() = draft != savedContent
    val canSave: Boolean
        get() = !isLoading && !isSaving && hasUnsavedChanges &&
            draftBytes <= maxBytes &&
            loadedRevision.isNotEmpty()
}

/**
 * 只更新核心记忆这一半，资源列表与它的加载状态原样保留。
 *
 * 资源列表是另一条异步链路（[io.github.mangi.eta.ui.app.AgentMemoryStore.refreshMemory] 里先起的
 * `loadResources`），两条回执谁先到没有保证；曾经这里直接 new 一份新状态，晚到的这条回执会把已经
 * 读到的资源整份抹掉，磁盘有记录、页面却显示「已保存 0 条」。
 */
internal fun AgentMemoryUiState.mergeCurated(
    enabled: Boolean,
    draft: String,
    savedContent: String,
    draftBytes: Int,
    coreBudgetChars: Int,
    loadedRevision: String,
): AgentMemoryUiState = copy(
    enabled = enabled,
    isLoading = false,
    isSaving = false,
    draft = draft,
    savedContent = savedContent,
    draftBytes = draftBytes,
    coreBudgetChars = coreBudgetChars,
    loadedRevision = loadedRevision,
    overwriteArmed = false,
)
