package io.github.mangi.eta.ui.state

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.agent.memory.MemoryArchiveEntry
import io.github.mangi.eta.agent.memory.MemoryArchiveException
import io.github.mangi.eta.agent.memory.MemoryArchiveStatus
import io.github.mangi.eta.agent.memory.MemoryResourcePolicy
import io.github.mangi.eta.agent.memory.MemoryResourceType
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AgentMemoryWriteResult
import io.github.mangi.eta.data.repository.MemoryArchiveRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.model.AgentMemoryUiState
import io.github.mangi.eta.ui.model.MemoryResourceUi
import io.github.mangi.eta.ui.model.mergeCurated
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 记忆页的读取、编辑与保存状态；与会话和 Agent run 无共享状态。 */
internal class AgentMemoryStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    private var hasLoadedOnce = false

    var memoryState by mutableStateOf(AgentMemoryUiState())
        private set

    fun refreshMemory() {
        if (!hasLoadedOnce) {
            memoryState = memoryState.copy(isLoading = true, notice = null)
        }
        loadResources()
        scope.launch(Dispatchers.IO) {
            runCatching {
                val snapshot = AgentMemoryRepository.snapshot()
                val enabled = AgentMemoryRepository.isEnabled()
                val contextWindow = RuntimeConfigRepository.currentRuntimeConfig()?.contextWindow
                MemoryLoadSnapshot(
                    snapshot = snapshot,
                    enabled = enabled,
                    coreBudget = AgentMemoryContextBuilder.coreBudgetChars(contextWindow),
                    pluginKey = MemoryArchiveRepository.memoryPluginKey(),
                )
            }.fold(
                onSuccess = { loaded ->
                    val snapshot = loaded.snapshot
                    val enabled = loaded.enabled
                    val coreBudget = loaded.coreBudget
                    withContext(Dispatchers.Main) {
                        val keepDraft = hasLoadedOnce && memoryState.hasUnsavedChanges
                        val nextDraft = if (keepDraft) memoryState.draft else snapshot.content
                        val nextBytes = if (keepDraft) memoryState.draftBytes else snapshot.byteSize
                        hasLoadedOnce = true
                        memoryState = memoryState.mergeCurated(
                            enabled = enabled,
                            draft = nextDraft,
                            savedContent = snapshot.content,
                            draftBytes = nextBytes,
                            coreBudgetChars = coreBudget,
                            loadedRevision = snapshot.revision,
                        ).copy(memoryPluginKey = loaded.pluginKey)
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_ui_load_failed") {
                        "Agent memory UI load failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        // 没读到内容就没有可比的 revision：留着上一条读到的那个，保存会拿它去比一份
                        // 已经变化过的磁盘内容，比中了就整份覆盖。这轮先把保存关掉。
                        memoryState = memoryState.copy(
                            isLoading = false,
                            loadedRevision = "",
                            overwriteArmed = false,
                            notice = appContext.getString(R.string.state_ui_failed_to_read_memory_please_try_again_later_caeaa6),
                        )
                    }
                },
            )
        }
    }

    fun setMemoryPluginKey(key: String) {
        val saved = runCatching { MemoryArchiveRepository.setMemoryPluginKey(key) }.getOrDefault(false)
        if (!saved) {
            memoryState = memoryState.copy(
                notice = appContext.getString(R.string.state_ui_memory_switch_failed_to_save_83b5d6),
            )
            return
        }
        memoryState = memoryState.copy(memoryPluginKey = key.trim(), notice = null)
    }

    fun updateMemoryDraft(content: String) {
        memoryState = memoryState.copy(
            draft = content,
            draftBytes = content.toByteArray(Charsets.UTF_8).size,
            notice = null,
        )
    }

    fun setMemoryEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            runCatching { AgentMemoryRepository.setEnabled(enabled) }
                .fold(
                    onSuccess = {
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(enabled = enabled, notice = null)
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_memory_toggle_failed") {
                            "Agent memory setting update failed: type=${throwable.safeLogType()}"
                        }
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(notice = appContext.getString(R.string.state_ui_memory_switch_failed_to_save_83b5d6))
                        }
                    },
                )
        }
    }

    fun saveMemory() {
        if (!memoryState.canSave) return
        val target = memoryState.draft
        val expectedRevision = memoryState.loadedRevision
        // 第一次永远按 revision 比；只有用户在提示之后再见一次保存，才整份替换磁盘内容。
        val overwrite = memoryState.overwriteArmed
        memoryState = memoryState.copy(isSaving = true, notice = null, overwriteArmed = false)
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (overwrite) {
                    AgentMemoryWriteResult.Success(AgentMemoryRepository.replaceAll(target))
                } else {
                    AgentMemoryRepository.replaceAllIfRevision(target, expectedRevision)
                }
            }.fold(
                onSuccess = { result ->
                    when (result) {
                        is AgentMemoryWriteResult.Success -> {
                            val snapshot = result.snapshot
                            withContext(Dispatchers.Main) {
                                memoryState = memoryState.copy(
                                    isSaving = false,
                                    savedContent = snapshot.content,
                                    draft = if (memoryState.draft == target) {
                                        snapshot.content
                                    } else {
                                        memoryState.draft
                                    },
                                    draftBytes = memoryState.draft.toByteArray(Charsets.UTF_8).size,
                                    loadedRevision = snapshot.revision,
                                    notice = appContext.getString(R.string.state_ui_memory_saved_a2c61c),
                                )
                            }
                        }
                        is AgentMemoryWriteResult.Conflict -> {
                            val snapshot = result.snapshot
                            withContext(Dispatchers.Main) {
                                memoryState = memoryState.copy(
                                    isSaving = false,
                                    savedContent = snapshot.content,
                                    loadedRevision = snapshot.revision,
                                    overwriteArmed = true,
                                    notice = appContext.getString(R.string.state_ui_the_memory_changed_while_this_page_was_open_4c17e2),
                                )
                            }
                        }
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_ui_save_failed") {
                        "Agent memory UI save failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            isSaving = false,
                            notice = throwable.message ?: appContext.getString(R.string.state_ui_memory_save_failed_1f501e),
                        )
                    }
                },
            )
        }
    }

    fun clearMemory() {
        if (memoryState.isSaving) return
        memoryState = memoryState.copy(isSaving = true, notice = null)
        scope.launch(Dispatchers.IO) {
            runCatching { AgentMemoryRepository.replaceAll("") }
                .fold(
                    onSuccess = { snapshot ->
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(
                                isSaving = false,
                                draft = "",
                                savedContent = "",
                                draftBytes = 0,
                                // 清空写的是磁盘现状：不跟着换 revision，之后第一次保存会撞到自己刚写的那一版。
                                loadedRevision = snapshot.revision,
                                overwriteArmed = false,
                                notice = appContext.getString(R.string.state_ui_memory_cleared_b415bb),
                            )
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_memory_ui_clear_failed") {
                            "Agent memory UI clear failed: type=${throwable.safeLogType()}"
                        }
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(
                                isSaving = false,
                                notice = throwable.message ?: appContext.getString(R.string.state_ui_memory_clearing_failed_7f0aba),
                            )
                        }
                    },
                )
        }
    }

    fun addResource(reason: String, type: MemoryResourceType, uri: String?, link: String?, title: String? = null) {
        val trimmedReason = reason.trim()
        val trimmedLink = link?.trim()?.takeIf { it.isNotEmpty() }
        val localUri = uri?.trim()?.takeIf { it.isNotEmpty() }
        if (memoryState.resourcesLoading) return
        if (trimmedReason.count { !it.isWhitespace() } < MemoryResourcePolicy.MIN_DESCRIPTION_CHARS) {
            memoryState = memoryState.copy(notice = appContext.getString(R.string.memory_resources_error_reason))
            return
        }
        if (type == MemoryResourceType.Link) {
            if (trimmedLink == null) {
                memoryState = memoryState.copy(notice = appContext.getString(R.string.memory_resources_error_link))
                return
            }
        } else if (localUri == null) {
            memoryState = memoryState.copy(notice = appContext.getString(R.string.memory_resources_error_unreadable))
            return
        }
        memoryState = memoryState.copy(notice = null, resourcesLoading = true)
        scope.launch(Dispatchers.IO) {
            val failure = runCatching {
                if (type == MemoryResourceType.Link) {
                    MemoryArchiveRepository.addUserLink(trimmedReason, trimmedLink!!, title)
                } else {
                    val parsed = Uri.parse(localUri!!)
                    val displayName = queryDisplayName(parsed)
                        ?: parsed.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                        ?: if (type == MemoryResourceType.Image) "image" else "file"
                    val mime = runCatching { appContext.contentResolver.getType(parsed) }.getOrNull()
                    MemoryArchiveRepository.addUserResource(trimmedReason, type, displayName, mime, open = {
                        appContext.contentResolver.openInputStream(parsed)
                            ?: throw IOException("所选文件已无法读取")
                    })
                }
            }.exceptionOrNull()
            if (failure != null) {
                reportResourceFailure("agent_memory_resource_add_failed", failure, R.string.memory_resources_add_failed)
            } else {
                reloadAfterResourceChange("agent_memory_resource_add_reload_failed")
            }
        }
    }

    fun confirmResource(id: String) = mutateResource(id, R.string.memory_resources_confirm_failed) {
        MemoryArchiveRepository.confirmPending(it)
    }

    fun removeResource(id: String) = mutateResource(id, R.string.memory_resources_remove_failed) {
        MemoryArchiveRepository.forget(it)
    }

    private fun mutateResource(id: String, fallbackRes: Int, action: (String) -> Unit) {
        if (memoryState.resourcesLoading) return
        memoryState = memoryState.copy(notice = null, resourcesLoading = true)
        scope.launch(Dispatchers.IO) {
            val failure = runCatching { action(id) }.exceptionOrNull()
            if (failure != null) {
                reportResourceFailure("agent_memory_resource_update_failed", failure, fallbackRes)
            } else {
                reloadAfterResourceChange("agent_memory_resource_reload_failed")
            }
        }
    }

    private suspend fun reportResourceFailure(logKey: String, throwable: Throwable, fallbackRes: Int) {
        AndroidAgentLogger.warnThrottled(logKey) {
            "Agent memory resource operation failed: type=${throwable.safeLogType()} " +
                "code=${(throwable as? MemoryArchiveException)?.code.orEmpty()}"
        }
        withContext(Dispatchers.Main) {
            memoryState = memoryState.copy(
                resourcesLoading = false,
                notice = resourceErrorText(throwable, fallbackRes),
            )
        }
    }

    /** 资源已经写成功，读列表失败只能说"没读到"，不能反过来讲成刚才那次没写进去。 */
    private suspend fun reloadAfterResourceChange(logKey: String) {
        runCatching { loadResourceSnapshot() }.fold(
            onSuccess = { snapshot -> withContext(Dispatchers.Main) { applyResourceSnapshot(snapshot) } },
            onFailure = { throwable ->
                AndroidAgentLogger.warnThrottled(logKey) {
                    "Agent memory resource reload failed: type=${throwable.safeLogType()}"
                }
                withContext(Dispatchers.Main) {
                    memoryState = memoryState.copy(
                        resourcesLoading = false,
                        notice = appContext.getString(R.string.memory_resources_load_failed),
                    )
                }
            },
        )
    }

    private fun loadResources() {
        if (memoryState.resourcesLoading) return
        memoryState = memoryState.copy(resourcesLoading = true)
        scope.launch(Dispatchers.IO) {
            runCatching { loadResourceSnapshot() }.fold(
                onSuccess = { snapshot -> withContext(Dispatchers.Main) { applyResourceSnapshot(snapshot) } },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_resources_load_failed") {
                        "Agent memory resources load failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            resourcesLoading = false,
                            notice = memoryState.notice ?: appContext.getString(
                                R.string.memory_resources_load_failed,
                            ),
                        )
                    }
                },
            )
        }
    }

    private fun loadResourceSnapshot(): ResourceSnapshot {
        val pending = ArrayList<MemoryResourceUi>()
        val active = ArrayList<MemoryResourceUi>()
        MemoryArchiveRepository.entries().forEach { entry ->
            val ui = entry.toResourceUi() ?: return@forEach
            if (ui.pending) pending += ui else active += ui
        }
        pending.sortByDescending { it.createdAtMillis }
        active.sortByDescending { it.createdAtMillis }
        return ResourceSnapshot(active, pending, MemoryArchiveRepository.usage().bytes)
    }

    private fun applyResourceSnapshot(snapshot: ResourceSnapshot) {
        memoryState = memoryState.copy(
            resourcesLoading = false,
            resources = snapshot.active,
            pendingResources = snapshot.pending,
            resourceBytes = snapshot.bytes,
        )
    }

    private fun MemoryArchiveEntry.toResourceUi(): MemoryResourceUi? {
        val resource = resource ?: return null
        val missing = resource.type != MemoryResourceType.Link && runCatching {
            val file = File(resource.locator)
            !file.isFile || !file.canRead()
        }.getOrDefault(true)
        return MemoryResourceUi(
            id = id,
            type = resource.type,
            title = resource.title,
            reason = text,
            link = resource.locator.takeIf { resource.type == MemoryResourceType.Link },
            pending = status == MemoryArchiveStatus.Pending,
            missing = missing,
            sizeBytes = resource.sizeBytes,
            createdAtMillis = createdAtMillis,
        )
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }.getOrNull()

    private fun resourceErrorText(throwable: Throwable, fallbackRes: Int): String {
        val res = when ((throwable as? MemoryArchiveException)?.code) {
            "MEMORY_RESOURCE_NEEDS_REASON" -> R.string.memory_resources_error_reason
            "MEMORY_SENSITIVE_CONTENT" -> R.string.memory_resources_error_sensitive
            "MEMORY_DUPLICATE" -> R.string.memory_resources_error_duplicate
            "MEMORY_RESOURCE_TOO_LARGE" -> R.string.memory_resources_error_too_large
            "MEMORY_RESOURCE_EMPTY" -> R.string.memory_resources_error_empty
            "MEMORY_RESOURCE_NOT_IMAGE" -> R.string.memory_resources_error_not_image
            "MEMORY_RESOURCE_STORAGE_FULL" -> R.string.memory_resources_error_storage_full
            "MEMORY_RESOURCE_INVALID", "MEMORY_RESOURCE_UNAVAILABLE", "MEMORY_RESOURCE_NOT_IMPORTED",
            "MEMORY_RESOURCE_WRITE_FAILED",
            -> R.string.memory_resources_error_unreadable
            else -> fallbackRes
        }
        return appContext.getString(res)
    }

    private data class ResourceSnapshot(
        val active: List<MemoryResourceUi>,
        val pending: List<MemoryResourceUi>,
        val bytes: Long,
    )

    fun dismissMemoryNotice() {
        memoryState = memoryState.copy(notice = null)
    }
}

private data class MemoryLoadSnapshot(
    val snapshot: io.github.mangi.eta.data.repository.AgentMemorySnapshot,
    val enabled: Boolean,
    val coreBudget: Int,
    val pluginKey: String,
)
