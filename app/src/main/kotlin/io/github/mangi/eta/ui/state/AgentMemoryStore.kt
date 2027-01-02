package io.github.mangi.eta.ui.state

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.agent.mind.MindProactiveNotificationManager
import io.github.mangi.eta.agent.mind.MindPulseCoordinator
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.mind.MindMarkdownStructuredCodec
import io.github.mangi.eta.data.mind.MindPulseRunState
import io.github.mangi.eta.data.mind.MindSettings
import io.github.mangi.eta.data.mind.MindTrustLevel
import io.github.mangi.eta.data.mind.MindVaultException
import io.github.mangi.eta.data.mind.MindVaultRepository
import io.github.mangi.eta.data.mind.MindVolume
import io.github.mangi.eta.data.mind.MindVolumeSnapshot
import io.github.mangi.eta.data.mind.MindWriteResult
import io.github.mangi.eta.data.repository.AgentMemoryException
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AgentMemoryWriteResult
import io.github.mangi.eta.data.repository.MemoryArchiveRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.model.AgentMemoryUiState
import io.github.mangi.eta.ui.model.MindBriefReaderUi
import io.github.mangi.eta.ui.model.MindBriefSummaryUi
import io.github.mangi.eta.ui.model.MindHistoryEntryUi
import io.github.mangi.eta.ui.model.MindPulseUiState
import io.github.mangi.eta.ui.model.MindStructuredItemUi
import io.github.mangi.eta.ui.model.MindStructuredSectionUi
import io.github.mangi.eta.ui.model.MindStudioCallbacks
import io.github.mangi.eta.ui.model.MindVolumeUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 三栏式透明心智书房（正在关注 / 长期印象 / 相处分寸）的状态与乐观并发（CAS）保存控制器。
 *
 * 所有手动保存与结构化编辑均携带快照 `revision` 提交至 [MindVaultRepository]，
 * 后台巡航若在编辑期间写入新版本，返回 `Conflict` 时保留用户草稿并提示核对，绝不盲目覆盖。
 */
internal class AgentMemoryStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private var hasLoadedOnce = false
    private var observersStarted = false

    private val callbacks = MindStudioCallbacks(
        onSelectVolume = ::selectVolume,
        onToggleRawMarkdownMode = ::toggleRawMarkdownMode,
        onTriggerManualPulse = ::triggerManualPulse,
        onAddItem = ::addStructuredItem,
        onEditItem = ::editStructuredItem,
        onForgetItem = ::forgetStructuredItem,
        onRefreshHistory = ::refreshHistory,
        onReadHistoryContent = ::readHistoryContent,
        onRollbackHistory = ::rollbackHistory,
        onReloadLatestAfterConflict = ::reloadVolumeAfterConflict,
        onDismissConflict = ::dismissVolumeConflict,
        onReadBrief = ::readBrief,
        onExportBrief = ::exportBriefToWorkspace,
        onDeleteBrief = ::deleteBrief,
        onSetMindEnabled = ::setMindEnabled,
        onSetMultiSourceEnabled = ::setMultiSourceEnabled,
        onSetProactiveNotificationsEnabled = ::setProactiveNotificationsEnabled,
        onUpdateExcludedPackages = ::updateExcludedPackages,
    )

    var memoryState by mutableStateOf(AgentMemoryUiState(callbacks = callbacks))
        private set

    fun refreshMemory() {
        ensureObserversStarted()
        if (!hasLoadedOnce) {
            memoryState = memoryState.copy(isLoading = true, notice = null, callbacks = callbacks)
        }
        loadResources()
        scope.launch(Dispatchers.IO) {
            runCatching {
                SettingsDataStore.init(appContext)
                AgentMemoryRepository.init(appContext)
                val snapshots = MindVolume.entries.associateWith { vol ->
                    MindVaultRepository.snapshot(appContext, vol)
                }
                val memoryEnabled = AgentMemoryRepository.isEnabled()
                val mindSettings = SettingsDataStore.mindSettings()
                val contextWindow = RuntimeConfigRepository.currentRuntimeConfig()?.contextWindow
                val coreBudget = AgentMemoryContextBuilder.coreBudgetChars(contextWindow)
                val briefs = loadBriefSummaries()
                val activeVolume = withContext(Dispatchers.Main) { memoryState.activeVolume }
                val history = loadHistoryEntries(activeVolume)
                LoadedVaultBundle(
                    snapshots = snapshots,
                    memoryEnabled = memoryEnabled,
                    mindSettings = mindSettings,
                    coreBudget = coreBudget,
                    briefs = briefs,
                    history = history,
                )
            }.fold(
                onSuccess = { bundle ->
                    withContext(Dispatchers.Main) {
                        val updatedVolumes = MindVolume.entries.associateWith { vol ->
                            val snap = bundle.snapshots.getValue(vol)
                            val prev = memoryState.volumes[vol]
                            val keepDraft = hasLoadedOnce && prev != null && prev.hasUnsavedChanges
                            projectVolumeState(
                                snapshot = snap,
                                draftOverride = if (keepDraft) prev.draft else null,
                                preserveConflict = keepDraft && prev.hasConflict,
                            )
                        }
                        hasLoadedOnce = true
                        val currentVol = updatedVolumes.getValue(memoryState.activeVolume)
                        memoryState = memoryState.copy(
                            enabled = bundle.memoryEnabled,
                            isLoading = false,
                            draft = currentVol.draft,
                            savedContent = currentVol.savedContent,
                            draftBytes = currentVol.draftBytes,
                            maxBytes = currentVol.maxBytes,
                            coreBudgetChars = bundle.coreBudget,
                            volumes = updatedVolumes,
                            briefs = bundle.briefs,
                            historyEntries = bundle.history,
                            mindSettings = bundle.mindSettings,
                            callbacks = callbacks,
                        )
                    }
                },
                onFailure = { throwable ->
                    if (throwable is CancellationException) throw throwable
                    AndroidAgentLogger.warnThrottled("agent_memory_ui_load_failed") {
                        "Agent mind studio load failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        // 没读到内容就没有可比的 revision：留着上一条读到的那个，保存会拿它去比一份
                        // 已经变化过的磁盘内容，比中了就整份覆盖。这轮先把保存关掉。
                        memoryState = memoryState.copy(
                            isLoading = false,
                            notice = appContext.getString(
                                R.string.state_ui_failed_to_read_memory_please_try_again_later_caeaa6,
                            ),
                            callbacks = callbacks,
                        )
                    }
                },
            )
        }
    }

    private fun ensureObserversStarted() {
        if (observersStarted) return
        observersStarted = true
        scope.launch(Dispatchers.IO) {
            runCatching { SettingsDataStore.init(appContext) }.getOrNull()
            runCatching { SettingsDataStore.mindSettingsFlow() }.getOrNull()?.collectLatest { settings ->
                withContext(Dispatchers.Main) {
                    memoryState = memoryState.copy(mindSettings = settings, callbacks = callbacks)
                }
            }
        }
        scope.launch {
            var wasRunning = false
            MindVaultRepository.pulseRunState.collect { runState ->
                val uiPulse = when (runState) {
                    MindPulseRunState.Idle -> MindPulseUiState.Idle
                    is MindPulseRunState.Running -> MindPulseUiState.Running(
                        stageLabel = runState.stageLabel,
                        startedAtMs = runState.startedAt,
                    )
                    is MindPulseRunState.Completed -> MindPulseUiState.Completed(
                        summary = runState.summary,
                        timestampMs = runState.timestampMs,
                    )
                }
                memoryState = memoryState.copy(pulseState = uiPulse, callbacks = callbacks)
                val isCompletedAfterRun = wasRunning && runState is MindPulseRunState.Completed
                wasRunning = runState is MindPulseRunState.Running
                if (isCompletedAfterRun && hasLoadedOnce) {
                    refreshMemory()
                }
            }
        }
    }

    fun selectVolume(volume: MindVolume) {
        if (memoryState.activeVolume == volume && memoryState.volumes.containsKey(volume)) return
        val targetVol = memoryState.volumes[volume]
        memoryState = if (targetVol != null) {
            memoryState.copy(
                activeVolume = volume,
                draft = targetVol.draft,
                savedContent = targetVol.savedContent,
                draftBytes = targetVol.draftBytes,
                maxBytes = targetVol.maxBytes,
                notice = null,
                callbacks = callbacks,
            )
        } else {
            memoryState.copy(activeVolume = volume, notice = null, callbacks = callbacks)
        }
        refreshHistory(volume)
    }

    private fun toggleRawMarkdownMode() {
        memoryState = memoryState.copy(
            isRawMarkdownMode = !memoryState.isRawMarkdownMode,
            callbacks = callbacks,
        )
    }

    private fun triggerManualPulse() {
        if (memoryState.pulseState is MindPulseUiState.Running) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                MindPulseCoordinator.triggerManualPulse(appContext)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("mind_manual_pulse_failed") {
                    "Manual mind pulse trigger failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    fun updateMemoryDraft(content: String) {
        val active = memoryState.activeVolume
        val bytes = content.toByteArray(Charsets.UTF_8).size
        val currentVol = memoryState.volumes[active] ?: MindVolumeUiState(
            volume = active,
            savedContent = memoryState.savedContent,
            maxBytes = active.maxBytes,
        )
        val updatedVol = currentVol.copy(draft = content, draftBytes = bytes)
        memoryState = memoryState.copy(
            draft = content,
            draftBytes = bytes,
            volumes = memoryState.volumes + (active to updatedVol),
            notice = null,
            callbacks = callbacks,
        )
    }

    fun setMemoryEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                AgentMemoryRepository.init(appContext)
                AgentMemoryRepository.setEnabled(enabled)
            }.fold(
                onSuccess = {
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(enabled = enabled, notice = null, callbacks = callbacks)
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_toggle_failed") {
                        "Agent memory setting update failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            notice = appContext.getString(R.string.state_ui_memory_switch_failed_to_save_83b5d6),
                            callbacks = callbacks,
                        )
                    }
                },
            )
        }
    }

    fun saveMemory() {
        if (!memoryState.canSave) return
        val volume = memoryState.activeVolume
        val target = memoryState.draft
        val expectedRevision = memoryState.volumes[volume]?.savedRevision.orEmpty()
        memoryState = memoryState.copy(isSaving = true, notice = null, callbacks = callbacks)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val writeResult = if (expectedRevision.isNotBlank()) {
                    MindVaultRepository.replaceVolumeIfRevision(
                        context = appContext,
                        volume = volume,
                        content = target,
                        expectedRevision = expectedRevision,
                        trustLevel = MindTrustLevel.T0_USER_DIRECT,
                        reason = "manual_edit",
                    )
                } else {
                    val fresh = MindVaultRepository.snapshot(appContext, volume)
                    MindVaultRepository.replaceVolumeIfRevision(
                        context = appContext,
                        volume = volume,
                        content = target,
                        expectedRevision = fresh.revision,
                        trustLevel = MindTrustLevel.T0_USER_DIRECT,
                        reason = "manual_edit",
                    )
                }
                val history = loadHistoryEntries(volume)
                writeResult to history
            }.fold(
                onSuccess = { (result, history) ->
                    withContext(Dispatchers.Main) {
                        when (result) {
                            is MindWriteResult.Success -> {
                                val currentVol = memoryState.volumes[volume]
                                val userTypedMore = currentVol != null && currentVol.draft != target
                                val nextVol = projectVolumeState(
                                    snapshot = result.snapshot,
                                    draftOverride = if (userTypedMore) currentVol.draft else null,
                                    preserveConflict = false,
                                )
                                applyVolumeUpdateOnMain(volume, nextVol, history)
                                Toast.makeText(
                                    appContext,
                                    appContext.getString(R.string.mind_notice_saved),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            is MindWriteResult.Conflict -> {
                                val currentVol = memoryState.volumes[volume]
                                val effectiveDraft = if (currentVol != null && currentVol.draft != target) {
                                    currentVol.draft
                                } else {
                                    target
                                }
                                val conflictedVol = projectVolumeState(
                                    snapshot = result.snapshot,
                                    draftOverride = effectiveDraft,
                                    preserveConflict = true,
                                )
                                applyVolumeUpdateOnMain(volume, conflictedVol, history)
                            }
                        }
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_ui_save_failed") {
                        "Agent mind volume save failed: volume=${volume.wireName} type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            isSaving = false,
                            notice = resolveSafeErrorNotice(
                                throwable = throwable,
                                fallbackRes = R.string.mind_notice_save_failed,
                            ),
                            callbacks = callbacks,
                        )
                    }
                },
            )
        }
    }

    fun clearMemory() {
        if (memoryState.isSaving) return
        val volume = memoryState.activeVolume
        val clearedContent = MindMarkdownStructuredCodec.defaultSkeleton(volume)
        val expectedRevision = memoryState.volumes[volume]?.savedRevision.orEmpty()
        memoryState = memoryState.copy(isSaving = true, notice = null, callbacks = callbacks)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val baseRevision = expectedRevision.ifBlank {
                    MindVaultRepository.snapshot(appContext, volume).revision
                }
                val result = MindVaultRepository.replaceVolumeIfRevision(
                    context = appContext,
                    volume = volume,
                    content = clearedContent,
                    expectedRevision = baseRevision,
                    trustLevel = MindTrustLevel.T0_USER_DIRECT,
                    reason = "manual_clear",
                )
                val history = loadHistoryEntries(volume)
                result to history
            }.fold(
                onSuccess = { (result, history) ->
                    withContext(Dispatchers.Main) {
                        when (result) {
                            is MindWriteResult.Success -> {
                                val nextVol = projectVolumeState(result.snapshot)
                                applyVolumeUpdateOnMain(volume, nextVol, history)
                                Toast.makeText(
                                    appContext,
                                    appContext.getString(R.string.state_ui_memory_cleared_b415bb),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            is MindWriteResult.Conflict -> {
                                val conflictedVol = projectVolumeState(
                                    snapshot = result.snapshot,
                                    draftOverride = memoryState.volumes[volume]?.draft,
                                    preserveConflict = true,
                                )
                                applyVolumeUpdateOnMain(volume, conflictedVol, history)
                            }
                        }
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_ui_clear_failed") {
                        "Agent mind volume clear failed: volume=${volume.wireName} type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            isSaving = false,
                            notice = resolveSafeErrorNotice(
                                throwable = throwable,
                                fallbackRes = R.string.state_ui_memory_clearing_failed_7f0aba,
                            ),
                            callbacks = callbacks,
                        )
                    }
                },
            )
        }
    }

    private fun addStructuredItem(volume: MindVolume, sectionTitle: String, text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty() || memoryState.isSaving) return
        memoryState = memoryState.copy(isSaving = true, notice = null, callbacks = callbacks)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val result = MindVaultRepository.upsertSectionItem(
                    context = appContext,
                    volume = volume,
                    sectionTitle = sectionTitle,
                    itemText = cleaned,
                    expectedRevision = null,
                    trustLevel = MindTrustLevel.T0_USER_DIRECT,
                    reason = "manual_add",
                )
                val history = loadHistoryEntries(volume)
                result to history
            }.fold(
                onSuccess = { (result, history) ->
                    withContext(Dispatchers.Main) {
                        handleStructuredWriteResult(volume, result, history)
                    }
                },
                onFailure = { throwable ->
                    if (throwable is CancellationException) throw throwable
                    AndroidAgentLogger.warnThrottled("mind_item_add_failed") {
                        "Mind structured item add failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            isSaving = false,
                            notice = resolveSafeErrorNotice(throwable, R.string.mind_notice_save_failed),
                            callbacks = callbacks,
                        )
                    }
                },
            )
        }
    }

    private fun editStructuredItem(volume: MindVolume, item: MindStructuredItemUi, newText: String) {
        val cleaned = newText.trim()
        if (cleaned.isEmpty() || memoryState.isSaving) return
        val expectedRevision = memoryState.volumes[volume]?.savedRevision?.takeIf { it.isNotBlank() }
        memoryState = memoryState.copy(isSaving = true, notice = null, callbacks = callbacks)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val result = MindVaultRepository.replaceSectionItem(
                    context = appContext,
                    volume = volume,
                    startLine = item.startLine,
                    endLine = item.endLine,
                    expectedText = item.text,
                    newItemText = cleaned,
                    isBullet = item.isBullet,
                    expectedRevision = expectedRevision,
                    trustLevel = MindTrustLevel.T0_USER_DIRECT,
                    reason = "manual_edit",
                )
                val history = loadHistoryEntries(volume)
                result to history
            }.fold(
                onSuccess = { (result, history) ->
                    withContext(Dispatchers.Main) {
                        when (result) {
                            is MindWriteResult.Success -> {
                                applyVolumeUpdateOnMain(volume, projectVolumeState(result.snapshot), history)
                            }
                            is MindWriteResult.Conflict -> {
                                applyVolumeUpdateOnMain(volume, projectVolumeState(result.snapshot), history)
                                memoryState = memoryState.copy(
                                    notice = appContext.getString(R.string.mind_notice_conflict_reloaded),
                                    callbacks = callbacks,
                                )
                            }
                        }
                    }
                },
                onFailure = { throwable ->
                    if (throwable is CancellationException) throw throwable
                    AndroidAgentLogger.warnThrottled("mind_item_edit_failed") {
                        "Mind structured item edit failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            isSaving = false,
                            notice = resolveSafeErrorNotice(throwable, R.string.mind_notice_save_failed),
                            callbacks = callbacks,
                        )
                    }
                },
            )
        }
    }

    private fun forgetStructuredItem(volume: MindVolume, item: MindStructuredItemUi) {
        if (memoryState.isSaving) return
        val expectedRevision = memoryState.volumes[volume]?.savedRevision?.takeIf { it.isNotBlank() }
        memoryState = memoryState.copy(isSaving = true, notice = null, callbacks = callbacks)
        scope.launch(Dispatchers.IO) {
            runCatching {
                MindVaultRepository.deleteSectionItem(
                    context = appContext,
                    volume = volume,
                    startLine = item.startLine,
                    endLine = item.endLine,
                    expectedText = item.text,
                    expectedRevision = expectedRevision,
                    trustLevel = MindTrustLevel.T0_USER_DIRECT,
                    reason = "cascade_forget",
                )
                val forgetOutcome = MindVaultRepository.cascadeForget(
                    context = appContext,
                    query = item.text,
                    cleanRapport = volume == MindVolume.RAPPORT,
                )
                forgetOutcome.dismissedDispatchIds.forEach { id ->
                    MindProactiveNotificationManager.cancelNotification(appContext, id)
                }
                val snapshots = MindVolume.entries.associateWith { vol ->
                    MindVaultRepository.snapshot(appContext, vol)
                }
                val briefs = loadBriefSummaries()
                val history = loadHistoryEntries(volume)
                Triple(snapshots, briefs, history)
            }.fold(
                onSuccess = { (snapshots, briefs, history) ->
                    withContext(Dispatchers.Main) {
                        val nextVolumes = MindVolume.entries.associateWith { vol ->
                            projectVolumeState(snapshots.getValue(vol))
                        }
                        val activeVol = nextVolumes.getValue(memoryState.activeVolume)
                        memoryState = memoryState.copy(
                            isSaving = false,
                            draft = activeVol.draft,
                            savedContent = activeVol.savedContent,
                            draftBytes = activeVol.draftBytes,
                            maxBytes = activeVol.maxBytes,
                            volumes = nextVolumes,
                            briefs = briefs,
                            historyEntries = if (memoryState.activeVolume == volume) {
                                history
                            } else {
                                memoryState.historyEntries
                            },
                            callbacks = callbacks,
                        )
                        Toast.makeText(
                            appContext,
                            appContext.getString(R.string.mind_item_forgotten_notice),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("mind_item_forget_failed") {
                        "Mind cascade forget failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            isSaving = false,
                            notice = resolveSafeErrorNotice(throwable, R.string.mind_notice_save_failed),
                            callbacks = callbacks,
                        )
                    }
                },
            )
        }
    }

    private fun refreshHistory(volume: MindVolume) {
        scope.launch(Dispatchers.IO) {
            val entries = runCatching { loadHistoryEntries(volume) }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                if (memoryState.activeVolume == volume) {
                    memoryState = memoryState.copy(historyEntries = entries, callbacks = callbacks)
                }
            }
        }
    }

    private suspend fun readHistoryContent(volume: MindVolume, snapshotId: String): String? =
        withContext(Dispatchers.IO) {
            runCatching { MindVaultRepository.readHistoryContent(appContext, volume, snapshotId) }.getOrNull()
        }

    private fun rollbackHistory(volume: MindVolume, snapshotId: String) {
        if (memoryState.isSaving) return
        val expectedRevision = memoryState.volumes[volume]?.savedRevision?.takeIf { it.isNotBlank() }
        memoryState = memoryState.copy(isSaving = true, notice = null, callbacks = callbacks)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val result = MindVaultRepository.rollbackToHistory(
                    context = appContext,
                    volume = volume,
                    snapshotId = snapshotId,
                    expectedCurrentRevision = expectedRevision,
                )
                val history = loadHistoryEntries(volume)
                result to history
            }.fold(
                onSuccess = { (result, history) ->
                    withContext(Dispatchers.Main) {
                        when (result) {
                            is MindWriteResult.Success -> {
                                val nextVol = projectVolumeState(result.snapshot)
                                applyVolumeUpdateOnMain(volume, nextVol, history)
                                Toast.makeText(
                                    appContext,
                                    appContext.getString(R.string.mind_notice_rolled_back),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            is MindWriteResult.Conflict -> {
                                val conflicted = projectVolumeState(
                                    snapshot = result.snapshot,
                                    draftOverride = memoryState.volumes[volume]?.draft,
                                    preserveConflict = true,
                                )
                                memoryState = memoryState.copy(
                                    isSaving = false,
                                    volumes = memoryState.volumes + (volume to conflicted),
                                    callbacks = callbacks,
                                )
                            }
                        }
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("mind_history_rollback_failed") {
                        "Mind history rollback failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            isSaving = false,
                            notice = resolveSafeErrorNotice(throwable, R.string.mind_notice_rollback_failed),
                            callbacks = callbacks,
                        )
                    }
                },
            )
        }
    }

    private fun reloadVolumeAfterConflict(volume: MindVolume) {
        scope.launch(Dispatchers.IO) {
            val snap = runCatching { MindVaultRepository.snapshot(appContext, volume) }.getOrNull()
                ?: return@launch
            val history = runCatching { loadHistoryEntries(volume) }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                val refreshed = projectVolumeState(snap, draftOverride = null, preserveConflict = false)
                applyVolumeUpdateOnMain(volume, refreshed, history)
            }
        }
    }

    private fun dismissVolumeConflict(volume: MindVolume) {
        val current = memoryState.volumes[volume] ?: return
        memoryState = memoryState.copy(
            volumes = memoryState.volumes + (volume to current.copy(hasConflict = false)),
            callbacks = callbacks,
        )
    }

    private suspend fun readBrief(slug: String): MindBriefReaderUi? = withContext(Dispatchers.IO) {
        runCatching {
            MindVaultRepository.readBrief(appContext, slug)?.let { doc ->
                MindBriefReaderUi(
                    slug = doc.slug,
                    title = doc.title,
                    summary = doc.summary,
                    content = doc.content,
                    updatedAtMs = doc.updatedAtMs,
                )
            }
        }.getOrNull()
    }

    private fun exportBriefToWorkspace(slug: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                MindVaultRepository.exportBriefToWorkspace(appContext, slug)
            }.fold(
                onSuccess = {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            appContext.getString(R.string.mind_brief_exported_hint, slug),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("mind_brief_export_failed") {
                        "Mind brief export failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            appContext.getString(R.string.mind_brief_export_failed),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }
    }

    private fun deleteBrief(slug: String) {
        val targetSummary = memoryState.briefs.firstOrNull { it.slug == slug }
        val activeVolSnapshot = memoryState.activeVolume
        scope.launch(Dispatchers.IO) {
            runCatching {
                val forgetOutcome = MindVaultRepository.cascadeForget(
                    context = appContext,
                    query = targetSummary?.title.orEmpty(),
                    topicKey = targetSummary?.topicKey?.takeIf { it.isNotBlank() },
                    briefSlug = slug,
                )
                forgetOutcome.dismissedDispatchIds.forEach { id ->
                    MindProactiveNotificationManager.cancelNotification(appContext, id)
                }
                val snapshots = MindVolume.entries.associateWith { vol ->
                    MindVaultRepository.snapshot(appContext, vol)
                }
                val briefs = loadBriefSummaries()
                val history = loadHistoryEntries(activeVolSnapshot)
                Triple(snapshots, briefs, history)
            }.onSuccess { (snapshots, briefs, history) ->
                withContext(Dispatchers.Main) {
                    val nextVolumes = MindVolume.entries.associateWith { vol ->
                        val prev = memoryState.volumes[vol]
                        val keepDraft = prev != null && prev.hasUnsavedChanges
                        projectVolumeState(
                            snapshot = snapshots.getValue(vol),
                            draftOverride = if (keepDraft) prev.draft else null,
                            preserveConflict = keepDraft && prev.hasConflict,
                        )
                    }
                    val activeVol = nextVolumes.getValue(memoryState.activeVolume)
                    memoryState = memoryState.copy(
                        draft = activeVol.draft,
                        savedContent = activeVol.savedContent,
                        draftBytes = activeVol.draftBytes,
                        maxBytes = activeVol.maxBytes,
                        volumes = nextVolumes,
                        briefs = briefs,
                        historyEntries = if (memoryState.activeVolume == activeVolSnapshot) {
                            history
                        } else {
                            memoryState.historyEntries
                        },
                        callbacks = callbacks,
                    )
                }
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable
                AndroidAgentLogger.warnThrottled("mind_brief_delete_failed") {
                    "Mind brief delete failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun setMindEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                SettingsDataStore.init(appContext)
                SettingsDataStore.setMindEnabled(enabled)
                MindPulseCoordinator.ensureScheduled(appContext)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("mind_enable_toggle_failed") {
                    "Mind enabled toggle failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun setMultiSourceEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                SettingsDataStore.init(appContext)
                SettingsDataStore.setMindMultiSourceEnabled(enabled)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("mind_multisource_toggle_failed") {
                    "Mind multi-source toggle failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun setProactiveNotificationsEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                SettingsDataStore.init(appContext)
                SettingsDataStore.setMindProactiveNotificationsEnabled(enabled)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("mind_notification_toggle_failed") {
                    "Mind notification toggle failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun updateExcludedPackages(packages: Set<String>) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                SettingsDataStore.init(appContext)
                SettingsDataStore.setMindExcludedPackages(packages)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("mind_excluded_pkgs_update_failed") {
                    "Mind excluded packages update failed: type=${throwable.safeLogType()}"
                }
            }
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
        memoryState = memoryState.copy(notice = null, callbacks = callbacks)
    }

    private fun handleStructuredWriteResult(
        volume: MindVolume,
        result: MindWriteResult,
        history: List<MindHistoryEntryUi>,
    ) {
        when (result) {
            is MindWriteResult.Success -> {
                val nextVol = projectVolumeState(result.snapshot)
                applyVolumeUpdateOnMain(volume, nextVol, history)
            }
            is MindWriteResult.Conflict -> {
                val nextVol = projectVolumeState(result.snapshot).copy(hasConflict = true)
                applyVolumeUpdateOnMain(volume, nextVol, history)
            }
        }
    }

    private fun applyVolumeUpdateOnMain(
        volume: MindVolume,
        nextVol: MindVolumeUiState,
        history: List<MindHistoryEntryUi>,
    ) {
        val updatedVolumes = memoryState.volumes + (volume to nextVol)
        val isActive = memoryState.activeVolume == volume
        memoryState = memoryState.copy(
            isSaving = false,
            draft = if (isActive) nextVol.draft else memoryState.draft,
            savedContent = if (isActive) nextVol.savedContent else memoryState.savedContent,
            draftBytes = if (isActive) nextVol.draftBytes else memoryState.draftBytes,
            maxBytes = if (isActive) nextVol.maxBytes else memoryState.maxBytes,
            volumes = updatedVolumes,
            historyEntries = if (isActive) history else memoryState.historyEntries,
            callbacks = callbacks,
        )
    }

    private fun loadBriefSummaries(): List<MindBriefSummaryUi> =
        MindVaultRepository.listBriefs(appContext, limit = 50).map { brief ->
            MindBriefSummaryUi(
                slug = brief.slug,
                title = brief.title,
                summary = brief.summary,
                byteSize = brief.byteSize,
                updatedAtMs = brief.updatedAtMs,
                topicKey = brief.topicKey,
            )
        }

    private fun loadHistoryEntries(volume: MindVolume): List<MindHistoryEntryUi> =
        MindVaultRepository.listHistory(appContext, volume).map { entry ->
            MindHistoryEntryUi(
                snapshotId = entry.snapshotId,
                revision = entry.revision,
                byteSize = entry.byteSize,
                lineCount = entry.lineCount,
                createdAtMs = entry.createdAtMs,
                reason = entry.reason,
            )
        }

    private fun resolveSafeErrorNotice(throwable: Throwable, fallbackRes: Int): String {
        val code = when (throwable) {
            is MindVaultException -> throwable.code
            is AgentMemoryException -> throwable.code
            else -> null
        }
        return when (code) {
            "MEMORY_TOO_LARGE",
            "MIND_VOLUME_TOO_LARGE",
            "MIND_BRIEF_TOO_LARGE",
            -> appContext.getString(R.string.mind_notice_over_limit)
            else -> appContext.getString(fallbackRes)
        }
    }

    private data class LoadedVaultBundle(
        val snapshots: Map<MindVolume, MindVolumeSnapshot>,
        val memoryEnabled: Boolean,
        val mindSettings: MindSettings,
        val coreBudget: Int,
        val briefs: List<MindBriefSummaryUi>,
        val history: List<MindHistoryEntryUi>,
    )

    companion object {
        internal fun projectVolumeState(
            snapshot: MindVolumeSnapshot,
            draftOverride: String? = null,
            preserveConflict: Boolean = false,
        ): MindVolumeUiState {
            val effectiveDraft = draftOverride ?: snapshot.content
            val sections = projectStructuredSections(snapshot.volume, snapshot.content)
            return MindVolumeUiState(
                volume = snapshot.volume,
                draft = effectiveDraft,
                savedContent = snapshot.content,
                savedRevision = snapshot.revision,
                draftBytes = effectiveDraft.toByteArray(Charsets.UTF_8).size,
                maxBytes = snapshot.volume.maxBytes,
                updatedAtMs = snapshot.updatedAtMs,
                isDefaultSkeleton = snapshot.isDefaultSkeleton,
                sections = sections,
                hasConflict = preserveConflict,
            )
        }

        internal fun projectStructuredSections(
            volume: MindVolume,
            markdown: String,
        ): List<MindStructuredSectionUi> {
            val parsed = MindMarkdownStructuredCodec.parse(markdown)
            val canonicalTitles = when (volume) {
                MindVolume.FOCUS -> MindMarkdownStructuredCodec.FOCUS_CANONICAL_SECTIONS
                MindVolume.MEMORY -> listOf(MindMarkdownStructuredCodec.MEMORY_SECTION_CORE)
                MindVolume.RAPPORT -> MindMarkdownStructuredCodec.RAPPORT_CANONICAL_SECTIONS
            }
            val consumedSectionIndices = HashSet<Int>()
            val resultSections = mutableListOf<MindStructuredSectionUi>()

            canonicalTitles.forEach { canonicalTitle ->
                val matchIndex = parsed.sections.indexOfFirst { sec ->
                    MindMarkdownStructuredCodec.canonicalizeSectionTitle(sec.title)
                        .equals(canonicalTitle, ignoreCase = true)
                }
                val matched = if (matchIndex >= 0) {
                    consumedSectionIndices += matchIndex
                    parsed.sections[matchIndex]
                } else {
                    null
                }
                resultSections += MindStructuredSectionUi(
                    title = canonicalTitle,
                    level = matched?.level?.takeIf { it > 0 } ?: 2,
                    items = matched?.entries?.map { entry ->
                        MindStructuredItemUi(
                            key = "${volume.wireName}:${canonicalTitle}:${entry.startLine}:${entry.endLine}",
                            sectionTitle = canonicalTitle,
                            text = entry.text,
                            startLine = entry.startLine,
                            endLine = entry.endLine,
                            isBullet = entry.isBullet,
                        )
                    }.orEmpty(),
                    isCanonical = true,
                )
            }

            parsed.sections.forEachIndexed { index, sec ->
                if (index in consumedSectionIndices) return@forEachIndexed
                if (sec.entries.isEmpty()) return@forEachIndexed
                val resolvedTitle = MindMarkdownStructuredCodec.canonicalizeSectionTitle(sec.title)
                    .ifEmpty { canonicalTitles.first() }
                // 若文件顶部存在无标题的列表或段落（如旧版 MEMORY.md），并入首个规范章节展示，避免孤立无名分组。
                if (sec.title.isBlank() && resultSections.isNotEmpty()) {
                    val first = resultSections[0]
                    val extraItems = sec.entries.map { entry ->
                        MindStructuredItemUi(
                            key = "${volume.wireName}:${first.title}:${entry.startLine}:${entry.endLine}",
                            sectionTitle = first.title,
                            text = entry.text,
                            startLine = entry.startLine,
                            endLine = entry.endLine,
                            isBullet = entry.isBullet,
                        )
                    }
                    resultSections[0] = first.copy(items = extraItems + first.items)
                } else {
                    resultSections += MindStructuredSectionUi(
                        title = resolvedTitle,
                        level = sec.level.takeIf { it > 0 } ?: 2,
                        items = sec.entries.map { entry ->
                            MindStructuredItemUi(
                                key = "${volume.wireName}:${resolvedTitle}:${entry.startLine}:${entry.endLine}",
                                sectionTitle = resolvedTitle,
                                text = entry.text,
                                startLine = entry.startLine,
                                endLine = entry.endLine,
                                isBullet = entry.isBullet,
                            )
                        },
                        isCanonical = false,
                    )
                }
            }

            val finalSections = if (
                volume == MindVolume.MEMORY &&
                resultSections.size > 1 &&
                resultSections.first().isCanonical &&
                resultSections.first().items.isEmpty()
            ) {
                // MEMORY.md 若以 `# 核心记忆` 作为一级总标题、实际条目收纳在 `## 时间线` 等二级章节下，
                // 过滤掉无直接条目的空「核心记忆」占位卡片，避免列表顶部出现冗余「暂无记录」。
                resultSections.drop(1)
            } else {
                resultSections
            }

            return finalSections
        }
    }
}

private data class MemoryLoadSnapshot(
    val snapshot: io.github.mangi.eta.data.repository.AgentMemorySnapshot,
    val enabled: Boolean,
    val coreBudget: Int,
    val pluginKey: String,
)
