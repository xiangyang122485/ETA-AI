package io.github.mangi.eta

import io.github.mangi.eta.agent.approval.AgentApprovalCenter
import io.github.mangi.eta.agent.approval.AgentApprovalNotification
import io.github.mangi.eta.agent.askuser.AgentAskUserCenter
import io.github.mangi.eta.agent.askuser.AgentAskUserNotification
import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Handler
import android.os.Looper
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.accessibility.AccessibilityAdbBinding
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.evolution.AgentEvolutionNotification
import io.github.mangi.eta.agent.evolution.EvolutionRuntime
import io.github.mangi.eta.agent.mcp.BuiltinHomeMcp
import io.github.mangi.eta.agent.mcp.server.McpServerHostSettingsRepository
import io.github.mangi.eta.agent.mcp.BuiltinJadxMcp
import io.github.mangi.eta.agent.mcp.BuiltinQqMcp
import io.github.mangi.eta.agent.qq.QqBotGateway
import io.github.mangi.eta.agent.runtime.AgentTaskCompletionNotification
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.DiagnosticFileLog
import io.github.mangi.eta.core.CrashJournal
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import io.github.mangi.eta.data.repository.HomeDeviceRepository
import io.github.mangi.eta.data.repository.KnowledgeRepository
import io.github.mangi.eta.data.repository.MemoryArchiveRepository
import io.github.mangi.eta.data.repository.QqBotRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.ui.screens.mcp.McpConnectorRemoteCatalog
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 模块 UI 进程的 Application。
 *
 * 在进程启动时注册 [XposedServiceHelper] 监听器，框架会通过 XposedProvider 推送 binder，
 * 随后 UI 即可拿到 [XposedService] 写入 RemotePreferences，跨进程同步到各 hook 进程。
 */
class EtaApp : Application(), XposedServiceHelper.OnServiceListener {

    /** 仅主进程创建；`:voice` / `:recognition` 等辅助进程保持为 null。 */
    internal var container: AppContainer? = null
        private set

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    override fun onCreate() {
        super.onCreate()
        if (!AppProcessPolicy.shouldInitializeApplicationServices(android.os.Process.isIsolated())) {
            return
        }
        DiagnosticFileLog.initialize(this)

        CrashJournal.initialize(this)
        AppStrings.init(this)
        Prefs.initLocal(this)
        McpServerHostSettingsRepository.init(this)
        if (!AppProcessPolicy.shouldInitializeFullRuntime(Application.getProcessName(), packageName)) {
            return
        }
        // 插件内核只属于主进程：辅助进程不注册插件、也不装崩溃归因处理器。
        EtaKernel.install(this)
        val appContainer = AppContainer(this).also(AppContainer::initialize)
        container = appContainer
        AdbAccess.initialize(this)
        AccessibilityAdbBinding.follow(this, appContainer.applicationScope)
        // 设置读得到之后才能起虚拟屏的看门狗：它第一件事就是订阅设置流。
        VirtualScreenCoordinator.initialize(this)
        MemoryArchiveRepository.init(this)
        KnowledgeRepository.init(this)
        io.github.mangi.eta.data.repository.ConnectorCatalogRepository.init(this)
        io.github.mangi.eta.data.repository.CompactionRepository.init(this)
        DeviceSpaceRepository.init(this)
        HomeDeviceRepository.init(this)
        QqBotRepository.init(this)
        // 审批请求的通知栏出口：App 在后台或熄屏时弹窗看不见，任务会一直等到十分钟上限，
        // 所以队列一变就同步一张带「允许/拒绝」的通知。
        AgentApprovalNotification.ensureChannel(this)
        // 阻塞式提问的通知出口：问题是停下来等人回答的，用户不在 App 里时只有通知能叫到他。
        AgentAskUserNotification.ensureChannel(this)
        // 技能建议的通知出口：建议在后台线程生成，用户可能不在建议页。
        AgentEvolutionNotification.ensureChannel(this)
        // 任务完成的通知出口：用户离开 App 后，这一轮的终态只能靠悬浮通知叫到他。
        AgentTaskCompletionNotification.ensureChannel(this)
        appContainer.applicationScope.launch(Dispatchers.IO) {
            EvolutionRuntime.retireLegacyPromptEntries(this@EtaApp)
        }
        appContainer.applicationScope.launch(Dispatchers.IO) {
            McpConnectorRemoteCatalog.loadCachedAndRefresh(this@EtaApp)
        }
        appContainer.applicationScope.launch {
            AgentApprovalCenter.pending.collect {
                AgentApprovalNotification.publish(this@EtaApp, it.firstOrNull(), it.size)
            }
        }
        appContainer.applicationScope.launch {
            AgentAskUserCenter.pending.collect {
                AgentAskUserNotification.publish(this@EtaApp, it.firstOrNull(), it.size)
            }
        }
        appContainer.applicationScope.launch(Dispatchers.IO) {
            runCatching {
                BuiltinJadxMcp.seedIfNeeded(this@EtaApp)
            }.onFailure { throwable ->
                AndroidAgentLogger.warn(
                    "builtin jadx mcp seed failed: type=${throwable.safeLogType()}"
                )
            }
            runCatching {
                BuiltinHomeMcp.seedIfNeeded(this@EtaApp)
            }.onFailure { throwable ->
                AndroidAgentLogger.warn(
                    "builtin home mcp seed failed: type=${throwable.safeLogType()}"
                )
            }
            runCatching {
                BuiltinQqMcp.seedIfNeeded(this@EtaApp)
            }.onFailure { throwable ->
                AndroidAgentLogger.warn(
                    "builtin qq mcp seed failed: type=${throwable.safeLogType()}"
                )
            }
            runCatching { QqBotGateway.startIfEnabled() }.onFailure { throwable ->
                AndroidAgentLogger.warn(
                    "qq gateway start failed: type=${throwable.safeLogType()}"
                )
            }
        }
        XposedServiceHelper.registerListener(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            BrowserSessionRegistry.releaseIdlePages()
        }
    }

    override fun onServiceBind(service: XposedService) {
        serviceInstance = service
        Prefs.reconcileAgentPreferences(service)
        dispatch(service)
    }

    override fun onServiceDied(service: XposedService) {
        // 只有当前持有的 service 死亡时才清空并派发 null；
        // 多 framework 场景下死掉的可能是已被替换的旧实例，无需影响 UI。
        if (serviceInstance === service) {
            serviceInstance = null
            dispatch(null)
        }
    }

    companion object {
        @Volatile
        var serviceInstance: XposedService? = null
            private set

        private val listeners = CopyOnWriteArraySet<ServiceStateListener>()
        private val mainHandler = Handler(Looper.getMainLooper())

        fun addServiceStateListener(listener: ServiceStateListener, notifyImmediately: Boolean) {
            listeners.add(listener)
            if (notifyImmediately) {
                dispatchTo(listener, serviceInstance)
            }
        }

        fun removeServiceStateListener(listener: ServiceStateListener) {
            listeners.remove(listener)
        }

        private fun dispatch(service: XposedService?) {
            listeners.forEach { dispatchTo(it, service) }
        }

        private fun dispatchTo(listener: ServiceStateListener, service: XposedService?) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                listener.onServiceStateChanged(service)
            } else {
                mainHandler.post {
                    if (listeners.contains(listener)) {
                        listener.onServiceStateChanged(service)
                    }
                }
            }
        }
    }
}
