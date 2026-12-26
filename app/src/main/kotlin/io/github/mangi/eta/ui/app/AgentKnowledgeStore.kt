package io.github.mangi.eta.ui.app

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.knowledge.KnowledgeDocument
import io.github.mangi.eta.agent.knowledge.KnowledgeException
import io.github.mangi.eta.agent.knowledge.KnowledgeStore
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.KnowledgeRepository
import io.github.mangi.eta.ui.model.AgentKnowledgeUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 知识库页的读写：导入、确认、删除都重新读一遍库，页面永远显示库里的真实状态。
 *
 * 用户导入立即生效（[KnowledgeRepository.addUserFile]）；Agent 收录的资料停在待确认区，
 * 确认动作只走这里，模型没有直接生效的口子。总开关与目录投影同源（[Prefs.Keys.AGENT_KNOWLEDGE_TOOLS]）。
 */
internal class AgentKnowledgeStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    var state by mutableStateOf(AgentKnowledgeUiState())
        private set

    fun refresh() {
        state = state.copy(isLoading = true)
        load(notice = null)
    }

    fun setEnabled(enabled: Boolean) {
        val preferences = Prefs.localAgentPreferences()
        val saved = preferences != null && runCatching {
            preferences.edit().putBoolean(Prefs.Keys.AGENT_KNOWLEDGE_TOOLS, enabled).commit()
        }.getOrDefault(false)
        if (!saved) {
            state = state.copy(notice = appContext.getString(R.string.knowledge_notice_switch_save_failed))
            return
        }
        Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
        state = state.copy(enabled = enabled, notice = null)
    }

    fun setParserKey(key: String) {
        val saved = runCatching { KnowledgeRepository.setParserKey(key) }.getOrDefault(false)
        if (!saved) {
            state = state.copy(notice = appContext.getString(R.string.knowledge_notice_switch_save_failed))
            return
        }
        state = state.copy(parserKey = key.trim(), notice = null)
    }

    fun importFile(uri: String, displayName: String, mime: String?) {
        state = state.copy(isImporting = true)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    KnowledgeRepository.addUserFile(
                        displayName = displayName,
                        mime = mime,
                        sourceLocator = uri,
                        open = {
                            appContext.contentResolver.openInputStream(Uri.parse(uri))
                                ?: throw KnowledgeException("KNOWLEDGE_READ_FAILED", "读不到选中的文件，请重试。")
                        },
                    )
                }
            }
            withContext(Dispatchers.Main) {
                state = state.copy(isImporting = false)
                val document = result.getOrNull()
                if (document != null) {
                    load(notice = appContext.getString(R.string.knowledge_notice_imported, document.title))
                } else {
                    val failure = result.exceptionOrNull()
                    AndroidAgentLogger.warn("Knowledge import failed: type=${failure?.safeLogType()}")
                    load(notice = failure?.message ?: appContext.getString(R.string.knowledge_notice_action_failed))
                }
            }
        }
    }

    fun confirm(id: String) = mutate(
        block = { KnowledgeRepository.confirmPending(id) },
        success = { appContext.getString(R.string.knowledge_notice_confirmed, it.title) },
    )

    fun delete(id: String) = mutate(
        block = { KnowledgeRepository.delete(id) },
        success = { appContext.getString(R.string.knowledge_notice_deleted, it.title) },
    )

    fun dismissNotice() {
        state = state.copy(notice = null)
    }

    private fun mutate(
        block: () -> KnowledgeDocument,
        success: (KnowledgeDocument) -> String,
    ) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(block) }
            withContext(Dispatchers.Main) {
                val document = result.getOrNull()
                if (document != null) {
                    load(notice = success(document))
                } else {
                    val failure = result.exceptionOrNull()
                    AndroidAgentLogger.warn("Knowledge UI action failed: type=${failure?.safeLogType()}")
                    load(notice = failure?.message ?: appContext.getString(R.string.knowledge_notice_action_failed))
                }
            }
        }
    }

    private fun load(notice: String?) {
        scope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                runCatching {
                    KnowledgeLoadSnapshot(
                        documents = KnowledgeRepository.documents(),
                        usage = KnowledgeRepository.usage(),
                        enabled = Prefs.isEnabled(Prefs.Keys.AGENT_KNOWLEDGE_TOOLS),
                        parserKey = KnowledgeRepository.parserKey(),
                    )
                }
            }
            withContext(Dispatchers.Main) {
                val loaded = snapshot.getOrNull()
                if (loaded == null) {
                    AndroidAgentLogger.warn("Knowledge list load failed: type=${snapshot.exceptionOrNull()?.safeLogType()}")
                }
                state = state.copy(
                    isLoading = false,
                    documents = loaded?.documents ?: state.documents,
                    usageBytes = loaded?.usage?.bytes ?: state.usageBytes,
                    maxBytes = loaded?.usage?.maxBytes ?: state.maxBytes,
                    enabled = loaded?.enabled ?: state.enabled,
                    parserKey = loaded?.parserKey ?: state.parserKey,
                    notice = notice ?: if (loaded == null) {
                        appContext.getString(R.string.knowledge_notice_load_failed)
                    } else null,
                )
            }
        }
    }
}

private data class KnowledgeLoadSnapshot(
    val documents: List<KnowledgeDocument>,
    val usage: KnowledgeStore.Usage,
    val enabled: Boolean,
    val parserKey: String,
)
