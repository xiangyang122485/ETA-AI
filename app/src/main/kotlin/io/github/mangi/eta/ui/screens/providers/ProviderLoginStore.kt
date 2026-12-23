package io.github.mangi.eta.ui.screens.providers

import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.auth.ProviderAccountSummary
import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.agent.auth.ProviderLoginPrompt
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.repository.ModelRepository
import io.github.mangi.eta.data.repository.OpenRouterKeyRepository
import io.github.mangi.eta.data.repository.catalog.RemoteModelFetcher
import io.github.mangi.eta.data.repository.ProviderCredentialRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ProviderLoginPhase { Idle, Loading, Saving, Authorizing, SyncingModels, Disconnecting }

internal data class ProviderLoginState(
    val authMode: String = ProviderAuthModes.API_KEY,
    val account: ProviderAccountSummary? = null,
    val prompt: ProviderLoginPrompt? = null,
    val phase: ProviderLoginPhase = ProviderLoginPhase.Idle,
    val message: String? = null,
) {
    val isBusy: Boolean get() = phase != ProviderLoginPhase.Idle
}

/** 登录会话归属当前配置页；浏览器切换不取消，离开页面则关闭轮询或回调监听。 */
internal class ProviderLoginStore(
    private val providerId: String,
    parentScope: CoroutineScope,
    private val operations: ProviderLoginOperations = RepositoryProviderLoginOperations,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val mutableState = MutableStateFlow(ProviderLoginState())
    val state = mutableState.asStateFlow()
    private var operation: Job? = null
    private var controller: AgentRunController? = null
    private var generation = 0L

    fun load(authMode: String, interrupted: Boolean = false) {
        if (mutableState.value.isBusy) return
        if (!ProviderAuthModes.isOAuth(authMode)) {
            mutableState.value = ProviderLoginState(authMode = authMode)
            return
        }
        runOperation(authMode, ProviderLoginPhase.Loading) { _, _ ->
            val account = withContext(ioDispatcher) { operations.account(providerId, authMode) }
            mutableState.update {
                it.copy(
                    account = account,
                    message = if (interrupted) {
                        AppStrings.get(
                            R.string.provider_i18n_login_interrupted,
                            "登录已中断，请重试",
                        )
                    } else {
                        null
                    },
                )
            }
        }
    }

    fun login(provider: ProviderSetting) {
        if (mutableState.value.isBusy || provider.id != providerId) return
        runOperation(provider.authMode, ProviderLoginPhase.Saving) { activeController, attempt ->
            withContext(ioDispatcher) { operations.save(provider) }
            activeController.throwIfCancelled()
            mutableState.update { it.copy(phase = ProviderLoginPhase.Authorizing) }
            val account = withContext(ioDispatcher) {
                operations.login(providerId, provider.authMode, activeController) { prompt ->
                    scope.launch {
                        // 「还在授权中」这条判据要和写回放在一起判：先读后写的话，
                        // 收尾那一次 phase=Idle 可能夹在中间被这次覆盖掉——页面上会留着一个
                        // 已经作废的授权码，按「取消」也清不掉。
                        if (generation != attempt || activeController.isCancelled) return@launch
                        mutableState.update {
                            if (it.phase == ProviderLoginPhase.Authorizing) it.copy(prompt = prompt) else it
                        }
                    }
                }
            }
            mutableState.update {
                it.copy(account = account, prompt = null, phase = ProviderLoginPhase.SyncingModels)
            }
            val count = withContext(ioDispatcher) { operations.syncModels(providerId, provider.authMode) }
            mutableState.update {
                it.copy(
                    message = AppStrings.quantity(
                        R.plurals.provider_i18n_login_synced_models,
                        count,
                        "已登录，已同步 %1\$d 个远端模型",
                        "已登录，已同步 %1\$d 个远端模型",
                        count,
                    ),
                )
            }
        }
    }

    fun disconnect() {
        val authMode = mutableState.value.authMode
        if (mutableState.value.isBusy || !ProviderAuthModes.isOAuth(authMode)) return
        runOperation(authMode, ProviderLoginPhase.Disconnecting) { activeController, _ ->
            val revoked = withContext(ioDispatcher) { operations.disconnect(providerId, authMode, activeController) }
            mutableState.update {
                it.copy(
                    account = null,
                    message = if (revoked == false) {
                        AppStrings.get(R.string.provider_i18n_logout_unconfirmed, "已退出登录，远端撤销未确认")
                    } else {
                        AppStrings.get(R.string.provider_i18n_logout_done, "已退出登录")
                    },
                )
            }
        }
    }

    /** 浏览器授权换回的只是普通 API Key：填进配置草稿，由用户保存后才写入服务商。 */
    fun loginForApiKey(provider: ProviderSetting, onKeyFilled: (String) -> Unit) {
        if (mutableState.value.isBusy || provider.id != providerId) return
        runOperation(ProviderAuthModes.API_KEY, ProviderLoginPhase.Authorizing) { activeController, attempt ->
            val key = withContext(ioDispatcher) {
                operations.mintApiKey(activeController) { prompt ->
                    scope.launch {
                        if (generation != attempt || activeController.isCancelled) return@launch
                        mutableState.update {
                            if (it.phase == ProviderLoginPhase.Authorizing) it.copy(prompt = prompt) else it
                        }
                    }
                }
            }
            activeController.throwIfCancelled()
            if (generation != attempt) return@runOperation
            onKeyFilled(key)
            mutableState.update { it.copy(message = "已获取 API Key，保存配置后生效") }
        }
    }

    fun cancel() {
        controller?.cancel()
        operation?.cancel()
        mutableState.update { it.copy(prompt = null) }
    }

    fun close() {
        generation++
        controller?.cancel()
        scope.cancel()
    }

    private fun runOperation(
        authMode: String,
        phase: ProviderLoginPhase,
        action: suspend (AgentRunController, Long) -> Unit,
    ) {
        val attempt = ++generation
        val activeController = AgentRunController()
        controller = activeController
        mutableState.update {
            it.copy(authMode = authMode, phase = phase, prompt = null, message = null)
        }
        operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                action(activeController, attempt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AgentRunCancelledException) {
                // 取消是用户结束当前授权，不显示失败提示。
            } catch (error: Exception) {
                if (generation == attempt && !activeController.isCancelled) {
                    mutableState.update { current ->
                        current.copy(
                            message = when (current.phase) {
                                ProviderLoginPhase.SyncingModels -> AppStrings.get(
                                    R.string.provider_i18n_login_sync_failed,
                                    "已登录，模型同步失败，请在模型页重新拉取",
                                )
                                else -> (error as? ProviderAuthException)?.message ?: when (phase) {
                                    ProviderLoginPhase.Loading -> AppStrings.get(
                                        R.string.provider_i18n_login_load_failed,
                                        "无法读取登录状态，请重试",
                                    )
                                    ProviderLoginPhase.Disconnecting -> AppStrings.get(
                                        R.string.provider_i18n_logout_failed,
                                        "退出登录失败，请重试",
                                    )
                                    else -> AppStrings.get(
                                        R.string.provider_i18n_login_failed,
                                        "登录失败，请重试",
                                    )
                                }
                            },
                        )
                    }
                }
            } finally {
                activeController.cancel()
                if (generation == attempt) {
                    controller = null
                    mutableState.update { it.copy(phase = ProviderLoginPhase.Idle, prompt = null) }
                }
            }
        }
    }
}

internal interface ProviderLoginOperations {
    suspend fun save(provider: ProviderSetting)
    fun account(providerId: String, authMode: String): ProviderAccountSummary?
    fun login(
        providerId: String,
        authMode: String,
        controller: AgentRunController,
        onPrompt: (ProviderLoginPrompt) -> Unit,
    ): ProviderAccountSummary
    suspend fun syncModels(providerId: String, authMode: String): Int
    fun disconnect(providerId: String, authMode: String, controller: AgentRunController): Boolean?
    fun mintApiKey(controller: AgentRunController, onPrompt: (ProviderLoginPrompt) -> Unit): String
}

private object RepositoryProviderLoginOperations : ProviderLoginOperations {
    override suspend fun save(provider: ProviderSetting) {
        ProviderRepository.updateProvider(provider)
        RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
    }

    override fun account(providerId: String, authMode: String): ProviderAccountSummary? =
        ProviderCredentialRepository.account(providerId, authMode)

    override fun login(
        providerId: String,
        authMode: String,
        controller: AgentRunController,
        onPrompt: (ProviderLoginPrompt) -> Unit,
    ): ProviderAccountSummary = ProviderCredentialRepository.login(providerId, authMode, controller, onPrompt)

    override suspend fun syncModels(providerId: String, authMode: String): Int {
        val provider = requireNotNull(ProviderRepository.providerById(providerId)) {
            AppStrings.get(R.string.provider_i18n_connection_missing, "服务商连接不存在")
        }
        if (provider.authMode != authMode) {
            throw ProviderAuthException(
                "oauth_session_changed",
                AppStrings.get(R.string.provider_i18n_auth_mode_changed, "服务商登录方式已变更，请重新拉取模型"),
            )
        }
        val catalog = RemoteModelFetcher.fetchCatalog(provider).getOrThrow()
        val result = ModelRepository.syncRemoteCatalog(catalog)
        RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
        return result.fetchedCount
    }

    override fun disconnect(providerId: String, authMode: String, controller: AgentRunController): Boolean? =
        ProviderCredentialRepository.disconnect(providerId, authMode, controller)

    override fun mintApiKey(controller: AgentRunController, onPrompt: (ProviderLoginPrompt) -> Unit): String =
        OpenRouterKeyRepository.login(controller, onPrompt)
}
