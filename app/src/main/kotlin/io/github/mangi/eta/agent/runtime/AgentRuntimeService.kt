package io.github.mangi.eta.agent.runtime

import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import android.annotation.SuppressLint
import android.app.Service
import android.app.ActivityOptions
import android.app.PendingIntent
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.conversationHandoffStartMode
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.pet.PetMoodBus
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.display.AdbDisplayState
import io.github.mangi.eta.agent.display.MirrorStreamState
import io.github.mangi.eta.agent.display.RootScreenOffBridge
import io.github.mangi.eta.agent.display.ScreenOffExecutionPolicy
import io.github.mangi.eta.agent.display.VirtualDisplayIdentity
import io.github.mangi.eta.agent.display.VirtualScreenCapture
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.overlay.AgentHapticFeedback
import io.github.mangi.eta.agent.overlay.AgentOverlayPhase
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.overlay.applyEvent
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.archive.AgentRunArchiveStore
import io.github.mangi.eta.agent.runtime.archive.AgentRuntimeResultStore
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeImageTransfer
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload
import io.github.mangi.eta.agent.runtime.ipc.AgentWireText
import io.github.mangi.eta.core.ModuleConfig

/**
 * 模块进程内的通用 Agent Runtime。
 *
 * Hook 入口只发送请求和接收结果；模型调用、工具执行、运行状态浮窗都在本服务中完成。
 */
internal class AgentRuntimeService : Service(), LifecycleOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private val mainHandler = Handler(Looper.getMainLooper())
    private val resultIo = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "agent-result-io") }

    /** eta-vd 的截帧泵单独一条线程：一次抓屏可能几十毫秒，不能跟结果落盘抢同一队。 */
    private val adbFrameIo = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "eta-vd-frame-pump") }
    @Volatile private var adbFramePumpToken: Any? = null
    @Volatile private var adbFramePumpIdentity: VirtualDisplayIdentity? = null
    @Volatile private var adbFrameSeedFailedIdentity: VirtualDisplayIdentity? = null
    private val serviceMessenger = Messenger(IncomingHandler())

    private val runs = RuntimeRunRegistry()
    private val guiControl = GuiControlCoordinator.shared
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var destroyed = false
    @Volatile private var lastGuiOwnerRunId: String? = null
    private var displayedRun: RuntimeRunRegistry.Run? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var localPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    internal val overlayHost by lazy {
        AgentRuntimeOverlayHost(
            serviceContext = this,
            lifecycleOwner = this,
            savedStateRegistryOwner = this,
            mainHandler = mainHandler,
            currentDisplayedRun = { displayedRun },
            isKeepScreenOn = { keepScreenOn.value },
            onPause = ::requestPause,
            onResume = ::requestResume,
            onStop = ::requestStop,
            onSupplement = ::requestSupplement,
            onDismissResult = ::dismissResult,
            onOpenEtaFromResult = ::openEtaFromResult,
        )
    }
    /** 并发运行的轮数：虚拟屏与屏幕常亮按它开合，见 [enterRun]。 */
    private val activeRuns = java.util.concurrent.atomic.AtomicInteger(0)
    private var screenAwake: AgentScreenAwakeLease? = null
    @Volatile
    private var screenOffRunRequested = false
    private val hideToken = Any()

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        overlayHost.attach()
        Prefs.localAgentPreferences()?.let { prefs ->
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == Prefs.Keys.AGENT_KEEP_SCREEN_ON_ENABLED) {
                    mainHandler.post(::updateKeepScreenOn)
                }
            }
            localPrefsListener = listener
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }
        serviceScope.launch { guiControl.state.collect(::applyGuiControlState) }
        serviceScope.launch {
            VirtualDisplayController.snapshots.collect { snapshot ->
                if (overlayHost.updateVirtualDisplay(snapshot)) {
                    displayedRun?.let(::syncActiveRunOverlayVisibility)
                    publishExecutionState()
                }
            }
        }
        // eta-vd 那套屏不走上面的快照流：账本、推流状态单独喂给浮窗，
        // 小窗才能知道"有没有屏、屏多大、画面到没到"。
        serviceScope.launch {
            VirtualScreenCoordinator.displayState.collect { state ->
                syncAdbCanvas(state)
                // 账本里的屏内包名直接决定通知文案与图标：它一变就得重发一次执行通知，
                // 否则要等下一次 overlay 状态变化才从「思考中」切成「正在进行 GUI 任务」。
                publishExecutionState()
            }
        }
        // 虚拟屏开关一开，主屏上不许再有氛围光：可能光效窗口比开关先建出来，这里补一刀。
        serviceScope.launch {
            VirtualScreenCoordinator.settingsState.collect { settings ->
                if (settings.enabled) overlayHost.removeAmbientGlow()
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        if (intent.action != AgentRuntimeWire.ACTION_BIND) return null
        return serviceMessenger.binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_KEEP_ALIVE || runs.all().isEmpty()) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (runs.all().isNotEmpty()) {
            AndroidAgentLogger.debug {
                "Agent runtime client unbound while run is active; detached run continues"
            }
        }
        return false
    }

    override fun onDestroy() {
        destroyed = true
        synchronized(this) {
            screenOffRunRequested = false
            RootScreenOffBridge.stop()
            screenAwake?.release()
            screenAwake = null
        }
        if (activeInstance === this) activeInstance = null
        localPrefsListener?.let { listener ->
            Prefs.localAgentPreferences()?.unregisterOnSharedPreferenceChangeListener(listener)
        }
        localPrefsListener = null
        setKeepScreenOn(false)
        runs.all().forEach { run ->
            run.releaseIncoming()
            run.session.cancel(
                AppStrings.get(R.string.runtime_err_service_stopped, "Agent Runtime 服务已停止")
            )
        }
        displayedRun = null
        serviceScope.cancel()
        stopAdbFramePump()
        VirtualDisplayController.clearExternalDisplay()
        adbFrameIo.shutdownNow()
        AgentExecutionService.updateRunStatus(this, null, activeRunCount = 0)
        resultIo.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        overlayHost.detachAndDestroy()
        VirtualDisplayController.release(this)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    /**
     * 把 adb 虚拟屏接进官方画布的快照流。
     *
     * 只有账本确认屏真在（holding、未降载、屏号有效）才发布；屏一没就清空并停泵——画布宁可回到
     * "没有屏"，也不能继续贴一张已经不存在的屏的旧帧。抓帧只在"需要看"的时候跑：
     * 胶囊小窗模式，或画布正展开；推流 LIVE 时整条让路，把系统截图门留给代理。
     */
    private fun syncAdbCanvas(state: AdbDisplayState?) {
        val identity = VirtualScreenCoordinator.identityFor(state)
        val usable = identity != null && state != null && state.isHolding && state.isAlive() && !state.parked &&
            state.displayId > 0 && state.width > 0 && state.height > 0
        if (!usable) {
            stopAdbFramePump()
            VirtualDisplayController.clearExternalDisplay()
            return
        }
        VirtualDisplayController.publishExternalDisplay(state.displayId, state.width, state.height, identity)
        if (adbFrameSeedFailedIdentity != identity) adbFrameSeedFailedIdentity = null
        if (adbFrameSeedFailedIdentity == identity) return
        if (adbFramePumpToken != null && adbFramePumpIdentity == identity) return
        stopAdbFramePump()
        val token = Any()
        adbFramePumpToken = token
        adbFramePumpIdentity = identity
        adbFrameIo.execute { runAdbFramePump(token, identity) }
    }

    private fun stopAdbFramePump() {
        adbFramePumpToken = null
        adbFramePumpIdentity = null
    }

    private fun runAdbFramePump(token: Any, identity: VirtualDisplayIdentity) {
        var seeded = false
        var seedAttempts = 0
        try {
            while (!destroyed && adbFramePumpToken === token) {
                val state = VirtualScreenCoordinator.displayState.value
                if (state == null || VirtualScreenCoordinator.identityFor(state) != identity ||
                    !state.isHolding || !state.isAlive() || state.parked
                ) {
                    return
                }
                // 只有胶囊实际挂出来或画廊展开时才抓；推流 ATTACHING/LIVE 时把截图门完整让开。
                val expanded = VirtualDisplayController.isStageExpanded()
                val visible = overlayHost.isCapsuleVisible || expanded
                if (!visible) return
                val stream = VirtualScreenCoordinator.mirrorStreamState.value
                val streamBusy = stream == MirrorStreamState.LIVE || stream == MirrorStreamState.ATTACHING
                if (visible && !streamBusy && (expanded || !seeded) && (expanded || seedAttempts < 3)) {
                    if (!seeded) seedAttempts++
                    val frame = runCatching {
                        VirtualScreenCapture.capture(
                            this,
                            identity.displayId,
                            sampleSize = 2,
                            expectedIdentity = identity,
                        )
                    }.getOrNull()
                    val bitmap = frame?.bitmap
                    if (bitmap != null && !bitmap.isRecycled && frame.identity == identity) {
                        VirtualDisplayController.publishExternalFrame(
                            bitmap = bitmap,
                            appPackage = frame.appPackage.orEmpty(),
                            appName = adbAppLabel(frame.appPackage),
                            identity = identity,
                        )
                        seeded = true
                    } else if (!expanded && seedAttempts >= 3) {
                        adbFrameSeedFailedIdentity = identity
                        AndroidAgentLogger.info(
                            "ADB canvas seed stopped identity=$identity error=${frame?.error ?: "capture_failed"}",
                        )
                        return
                    } else if (bitmap != null && frame?.identity != identity && !bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                }
                try {
                    Thread.sleep(ADB_FRAME_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        } finally {
            if (adbFramePumpToken === token) {
                adbFramePumpToken = null
                adbFramePumpIdentity = null
            }
        }
    }

    private fun adbAppLabel(packageName: String?): String {
        if (packageName.isNullOrBlank()) return ""
        return runCatching {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault("")
    }

    private inner class IncomingHandler : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (!isMessageSenderAllowed(msg)) {
                if (msg.what == AgentRuntimeWire.MSG_START_RUN) {
                    AgentRuntimeWire.closeImageDescriptors(msg.data)
                } else if (msg.what == AgentRuntimeWire.MSG_STEER) {
                    AgentWireText.close(msg.data)
                }
                return
            }
            when (msg.what) {
                AgentRuntimeWire.MSG_START_RUN -> {
                    val data = msg.data
                    if (data == null) {
                        finishWithFailure(
                            AppStrings.get(R.string.runtime_err_missing_body, "Agent Runtime 请求缺少消息体"),
                            msg.replyTo,
                        )
                        return
                    }
                    val incoming = runCatching {
                        AgentRuntimeWire.incomingRunRequestFromBundle(data)
                    }.getOrElse { throwable ->
                        AndroidAgentLogger.warnThrottled("runtime_invalid_start_request") {
                            "Agent runtime rejected invalid start request: type=${throwable.safeLogType()}"
                        }
                        finishWithFailure(
                            AppStrings.get(R.string.runtime_err_invalid_format, "Agent Runtime 请求格式无效"),
                            msg.replyTo,
                        )
                        return
                    }
                    val request = incoming.request
                    if (request.runId.isBlank() || (request.operation != AgentRuntimeWire.OP_COMPACT && request.prompt.isBlank() && incoming.images.isEmpty() && !incoming.hasDeferredPrompt)) {
                        incoming.close()
                        finishWithFailure(
                            AppStrings.get(
                                R.string.runtime_err_missing_input,
                                "Agent Runtime 请求缺少 runId 或用户输入",
                            ),
                            msg.replyTo,
                        )
                        return
                    }
                    ingestRunRequest(incoming, msg.replyTo, msg.sendingUid == android.os.Process.myUid())
                }

                AgentRuntimeWire.MSG_CANCEL -> {
                    val runId = msg.data?.let(AgentRuntimeWire::runIdFromBundle).orEmpty()
                    if (runId.isNotBlank()) cancelRun(runId)
                }

                AgentRuntimeWire.MSG_CANCEL_SUBAGENT -> {
                    val data = msg.data ?: return
                    val (runId, toolCallId, subagentId) = AgentRuntimeWire.cancelSubagentTargetFromBundle(data)
                    if (toolCallId.isNotBlank() || subagentId.isNotBlank()) {
                        io.github.mangi.eta.agent.subagent.SubagentSessionStore.cancelSubagentByUser(
                            parentRunId = runId,
                            toolCallId = toolCallId,
                            subagentId = subagentId,
                        )
                    }
                }

                AgentRuntimeWire.MSG_STEER -> {
                    steerRun(msg.data, msg.replyTo)
                }

                AgentRuntimeWire.MSG_ACK_RESULT -> {
                    val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                    dispatchResultIo { AgentRuntimeResultStore.remove(this@AgentRuntimeService, runId) }
                }

                AgentRuntimeWire.MSG_READ_CONTEXT_RESULT -> {
                    val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                    val owner = msg.data.getString("context_owner").orEmpty()
                    val replyTo = msg.replyTo
                    dispatchResultIo {
                        val target = AgentRuntimeResultStore.readOwned(this@AgentRuntimeService, runId, owner)
                        sendResultNow(
                            replyTo,
                            target?.result ?: AgentRuntimeWire.RunResult(
                                runId,
                                false,
                                "",
                                AppStrings.get(
                                    R.string.runtime_err_full_result_unavailable,
                                    "完整运行结果不可用",
                                ),
                                contextSnapshotRef = runId,
                            ),
                        )
                    }
                }

                AgentRuntimeWire.MSG_DRAIN_RESULTS -> {
                    sendDrainedResults(msg.replyTo, msg.data?.getBoolean("complete_result_refs") == true)
                }

                AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN -> {
                    sendActiveRun(msg.replyTo)
                }

                AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS -> {
                    sendActiveRuns(msg.replyTo)
                }

                AgentRuntimeWire.MSG_ATTACH_RUN -> {
                    attachRun(
                        runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return),
                        replyTo = msg.replyTo,
                    )
                }

                AgentRuntimeWire.MSG_SUPPLEMENT_RUN -> {
                    val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                    val accepted = supplementChatRun(runId, msg.data?.getString("supplement_text").orEmpty())
                    runCatching {
                        msg.replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_SUPPLEMENT_RUN_RESPONSE).apply {
                            data = AgentRuntimeWire.attachRunResponseBundle(runId, accepted)
                        })
                    }
                }
            }
        }
    }

    private fun ingestRunRequest(
        incoming: AgentRuntimeWire.IncomingRunRequest,
        replyTo: Messenger?,
        isEtaProcess: Boolean,
    ) {
        val run = admitRun(incoming.request, replyTo, incoming) ?: return
        thread(name = "agent-runtime-image-ingest") {
            val prepared = runCatching {
                run.session.controller.throwIfCancelled()
                run.awaitPredecessors()
                val request = AgentRuntimeRequestConfigResolver.constrainPresentation(
                    AgentRuntimeImageTransfer.materialize(incoming), isEtaProcess,
                )
                if (!AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request)) {
                    request
                } else {
                    val runtimeConfig = runBlocking {
                        if (AgentRuntimeRequestConfigResolver.usesDefaultRuntimeConfig(request)) {
                            RuntimeConfigRepository.assistantOverlayRuntimeConfig()
                        } else {
                            RuntimeConfigRepository.oauthRuntimeConfigFor(
                                providerId = request.config.providerId,
                                authMode = request.config.authMode,
                                modelName = request.config.model,
                            )
                        }
                    } ?: throw RuntimeConfigUnavailableException()
                    AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, runtimeConfig)
                }
            }
            mainHandler.post {
                run.releaseIncoming()
                if (destroyed || !runs.contains(run) || run.session.controller.isCancelled) return@post
                prepared.fold(
                    onSuccess = { request ->
                        val permissions = AgentRuntimePolicy.permissions(
                            Prefs.localAgentPreferences()
                        )
                        run.prepared(
                            request.copy(
                                config = AgentRuntimePolicy.constrain(request.config, permissions),
                            ),
                        )
                        executePreparedRun(run)
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("runtime_request_prepare_failed") {
                            "Agent runtime request preparation failed: type=${throwable.safeLogType()}"
                        }
                        failBeforeExecution(
                            run,
                            runtimePreparationFailureMessage(throwable),
                        )
                    },
                )
            }
        }
    }

    private fun startRun(
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger? = null,
    ) {
        val run = admitRun(request, replyTo) ?: return
        run.prepared(request)
        executePreparedRun(run)
    }

    private fun admitRun(
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger?,
        incoming: AgentRuntimeWire.IncomingRunRequest? = null,
    ): RuntimeRunRegistry.Run? {
        if (destroyed) {
            incoming?.close()
            sendRequestIngestedTo(replyTo, request.runId)
            sendResultTo(
                replyTo,
                AgentRuntimeWire.RunResult(
                    request.runId,
                    false,
                    "",
                    AppStrings.get(R.string.runtime_err_service_stopped, "Agent Runtime 服务已停止"),
                ),
            )
            return null
        }
        val admission = runs.admit(request) {
            lateinit var session: AgentRuntimeSession
            session = AgentRuntimeSession(
                runId = request.runId,
                operation = request.operation,
                eventSink = { event -> sendEventTo(replyTo, event) },
                resultSink = { result -> sendResultTo(replyTo, result) },
                beforeTerminalPublish = {
                    runs.finish(request.runId, session)?.releaseIncoming()
                    AgentExecutionService.release("run:${request.runId}")
                    mainHandler.post {
                        if (!destroyed) {
                            publishExecutionState()
                            updateKeepScreenOn()
                            if (runs.all().isEmpty() && displayedRun == null && !guiControl.state.value.userPaused) stopSelf()
                        }
                    }
                },
            )
            RuntimeRunRegistry.Run(request, session, incoming) {
                sendRequestIngestedTo(replyTo, request.runId)
            }
        }
        val run = when (admission) {
            is RuntimeRunRegistry.Admission.Accepted -> admission.run
            is RuntimeRunRegistry.Admission.Duplicate -> {
                incoming?.close()
                sendRequestIngestedTo(replyTo, request.runId)
                if (replyTo != null) {
                    val attached = admission.run.session.attach(
                        eventSink = { event -> sendEventTo(replyTo, event) },
                        resultSink = { result -> sendResultTo(replyTo, result) },
                    )
                    if (!attached) sendResultTo(
                        replyTo,
                        AgentRuntimeWire.RunResult(
                            request.runId,
                            false,
                            "",
                            AppStrings.get(
                                R.string.runtime_err_finished_recover,
                                "任务已结束，请恢复完整结果",
                            ),
                            contextSnapshotRef = request.runId,
                            operation = request.operation,
                        ),
                    )
                }
                return null
            }
            is RuntimeRunRegistry.Admission.Rejected -> {
                incoming?.close()
                sendRequestIngestedTo(replyTo, request.runId)
                AndroidAgentLogger.debug { "Agent runtime request rejected: code=${admission.code}" }
                sendResultTo(replyTo, AgentRuntimeWire.RunResult(
                    request.runId, false, "", admission.message,
                    operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
                ))
                return null
            }
        }
        // Root 入口保留原有绑定服务生命周期；新增 FGS 不能成为厂商后台入口的新前置权限。
        // 静默定时任务与主动心智脉搏在设备具备后台豁免时跳过 FGS，做到运行时 0 通知。
        val silentBackgroundRun = isSilentBackgroundRun(request)
        val isMindPulseRun = request.handoff?.source == AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE
        val skipForegroundLease = isMindPulseRun ||
            (silentBackgroundRun && ScheduledTaskRunner.canRunSilentlyWithoutForegroundService(this))
        if (!skipForegroundLease) {
            val allowBoundFallback = RootAccess.isGranted
            val executionHeld = AgentExecutionService.acquire(
                this, "run:${request.runId}", allowBoundFallback = allowBoundFallback,
            ) { mainHandler.post { cancelRun(request.runId) } }
            if (!executionHeld && !allowBoundFallback) {
                failBeforeExecution(
                    run,
                    AppStrings.get(
                        R.string.runtime_err_fgs_start_failed,
                        "无法启动后台执行服务，请返回 Eta 后重试",
                    ),
                )
                return null
            }
        }
        admission.replacedRuns.forEach { cancelRun(it.runId) }
        runCatching {
            startService(Intent(this, AgentRuntimeService::class.java).setAction(ACTION_KEEP_ALIVE))
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_keep_alive_start_failed") {
                "Agent runtime keep-alive start failed: type=${throwable.safeLogType()}"
            }
        }
        val isUiChatRun = request.operation == AgentRuntimeWire.OP_CHAT &&
            request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
        val isBackgroundWakeup = BackgroundJobWakeupCoordinator.shared.consumeWakeupRunId(request.runId)
        if (isUiChatRun) {
            if (isBackgroundWakeup) {
                val queuedNotices = BackgroundJobWakeupCoordinator.shared.markWakeupAdmitted(run.conversationId)
                queuedNotices.forEach { notice ->
                    run.supplement(notice, displayInUi = false)
                }
                backgroundWakeupStartedState.tryEmit(run.conversationId)
            } else {
                BackgroundJobWakeupCoordinator.shared.recordUserTurn(run.conversationId)
            }
        }
        publishExecutionState()
        updateKeepScreenOn()
        return run
    }

    private fun failBeforeExecution(run: RuntimeRunRegistry.Run, message: String) {
        run.releaseIncoming()
        val result = AgentRuntimeWire.RunResult(
            run.runId, false, "", message,
            operation = run.request.operation, rewriteTargetMessageId = run.request.rewriteTargetMessageId,
        )
        dispatchResultIo {
            run.session.complete(result) {
                runCatching { persistRunArtifacts(run.snapshotRequest(), result, emptyList()) }
                    .onFailure { throwable ->
                        AndroidAgentLogger.error("Agent runtime preparation result persistence failed: type=${throwable.safeLogType()}")
                    }
            }
        }
    }

    private fun executePreparedRun(run: RuntimeRunRegistry.Run) {
        if (!runs.contains(run)) return
        enterRun()
        // enterRun 与 leaveRun 必须成对：工作线程真正跑起来之前任一步失败，这里要自己还回去，
        // 否则 activeRuns 停在 1（之后每轮都不再建屏、不再拿锁），常亮锁与虚拟屏留到进程死亡。
        val screenOnBinding = runCatching {
            run.session.controller.register { mainHandler.post(::updateKeepScreenOn) }
        }.getOrElse { throwable ->
            leaveRun()
            AndroidAgentLogger.error("Agent runtime screen binding failed: type=${throwable.safeLogType()}")
            failBeforeExecution(run, "无法启动代理执行，请重试")
            return
        }
        try {
            thread(name = "agent-runtime") {
                try {
                    executeRun(run)
                } finally {
                    leaveRun()
                    screenOnBinding.close()
                }
            }
        } catch (throwable: Throwable) {
            screenOnBinding.close()
            leaveRun()
            AndroidAgentLogger.error("Agent runtime thread start failed: type=${throwable.safeLogType()}")
            failBeforeExecution(run, "无法启动代理执行，请重试")
        }
    }

    /**
     * 多会话并发时虚拟屏与屏幕常亮都只有一份：第一轮负责建屏、拿锁，最后一轮负责还。
     *
     * 不按轮次各拿一份的理由：屏幕常亮锁按 tag 生效且不计引用，任何一轮先释放都会让还在跑的另一轮
     * 失去保护；虚拟屏同理，第一轮结束就把屏拆掉，后面几轮的动作会落回用户主屏。
     */
    @Synchronized
    private fun enterRun() {
        if (activeRuns.incrementAndGet() != 1) return
        // 一次运行是"该有虚拟屏"的唯一信号：屏建在主屏之外，代理的动作才不会落到用户正在看的屏上。
        // 这里只是发个异步请求（建屏约 1 秒），不占运行启动的时间。
        VirtualScreenCoordinator.onRunStarted()
        // 拿锁与释放必须落在一起：中间任一步抛异常就再也没人还锁，屏幕会一直亮到进程死。
        // 系统到点自己熄屏会把代理屏一起打灭，观察与动作双双退回用户主屏（2026-10-27 实测）；
        // 用户自己按电源键不受影响——那种情况由工具层的 DISPLAY_OFF 闸停手。
        // Root 息屏执行开启时改走另一条路：CPU 只拿 PARTIAL 锁，由 root 助手熄灭物理背光并让
        // 逻辑显示保持唤醒，虚拟屏与 GUI 在息屏下继续可用。助手启动失败则回退原有的亮屏 + 拦截。
        val allowScreenOff = ScreenOffExecutionPolicy.shouldEnable(
            allowSetting = VirtualScreenCoordinator.settingsState.value.allowScreenOffExecution,
            rootGranted = RootAccess.isGranted,
        )
        screenOffRunRequested = allowScreenOff
        screenAwake = AgentScreenAwakeLease(this).also { it.acquire(screenOffMode = allowScreenOff) }
        if (allowScreenOff) {
            RootScreenOffBridge.start(this) { ready ->
                if (ready) return@start
                AndroidAgentLogger.warn("Root screen-off helper unavailable; falling back to screen-awake policy")
                synchronized(this) {
                    if (activeRuns.get() > 0 && screenOffRunRequested) {
                        val lease = AgentScreenAwakeLease(this)
                        if (lease.acquire()) {
                            screenAwake?.release()
                            screenAwake = lease
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    private fun leaveRun() {
        if (activeRuns.decrementAndGet() != 0) return
        screenOffRunRequested = false
        RootScreenOffBridge.stop()
        screenAwake?.release()
        screenAwake = null
        VirtualScreenCoordinator.onRunFinished()
    }

    private fun executeRun(run: RuntimeRunRegistry.Run) {
        val outcome = AgentRuntimeRunExecutor(
            context = this,
            guiControl = guiControl,
            currentPermissions = ::currentRuntimePermissions,
            snapshotRequest = run::snapshotRequest,
            onAcceptedEvent = { event, _ ->
                handleAcceptedRunEvent(run, event)
            },
            persistArtifacts = ::persistRunArtifacts,
        ).execute(run.session, run.request)
        val completedRequest = outcome.completedRequest
        val completedResponse = outcome.response
        if (completedRequest != null && completedResponse != null) {
            BackgroundJobWakeupCoordinator.shared.recordCompletedTurn(
                conversationId = run.conversationId,
                request = completedRequest,
                response = completedResponse,
            )
        } else if (run.request.operation == AgentRuntimeWire.OP_CHAT &&
            run.request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
        ) {
            BackgroundJobWakeupCoordinator.shared.recordRunEndedWithoutCompletion(run.conversationId)
        }
        if (!outcome.shouldUpdateHost) return
        postTerminalOverlay(
            run = run,
            result = outcome.result,
            completedContext = completedResponse?.let { response ->
                completedRequest?.let { request ->
                    RuntimeRunRegistry.CompletedContext(
                        request = request,
                        response = response,
                    )
                }
            },
        )
    }

    private fun handleAcceptedRunEvent(
        run: RuntimeRunRegistry.Run,
        event: AgentEvent,
    ) {
        if (event is AgentEvent.GuiControlChanged) {
            run.guiStatus = event.status
            if (event.status == GuiControlStatus.Acquired) lastGuiOwnerRunId = run.runId
        }
        mainHandler.post {
            if (destroyed) return@post
            val guiState = guiControl.state.value
            val ownsGui = guiState.ownerRunId == run.runId
            // StateFlow 可以合并短暂的获得与释放；终态归属仍以顺序事件记录的最后所有者为准。
            if (event is AgentEvent.GuiControlChanged && event.status == GuiControlStatus.Acquired &&
                !guiState.userPaused && lastGuiOwnerRunId == run.runId && (ownsGui || guiState.ownerRunId == null)) {
                bindDisplayedRun(run)
            }
            if (AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(event, true)) {
                run.hasExecutedForegroundTool = true
            }
            runCatching {
                run.overlayState = run.overlayState.applyEvent(event)
                if (displayedRun === run && ownsGui && !run.session.isTerminal) {
                    overlayHost.overlayState = run.overlayState
                    syncActiveRunOverlayVisibility(run)
                }
                publishExecutionState()
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_overlay_event_failed") {
                    "Agent runtime overlay event failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun persistRunArtifacts(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>,
    ) {
        // outbox 是终态与在途 checkpoint 之间的提交点；失败时保留 checkpoint 供下次恢复。
        persistCompletedRun(request, result)
        runCatching { persistArchivedRun(request, result, events) }
            .onFailure { throwable ->
                AndroidAgentLogger.error(
                    "Agent runtime archive persistence failed: type=${throwable.safeLogType()}"
                )
            }
        // 用户不在 App 里时，这一轮的终态只有通知能告诉他；失败同样要叫到人。
        if (AgentTaskCompletionNotification.shouldNotify(request, MainActivity.isInForeground)) {
            runCatching { AgentTaskCompletionNotification.show(this, request, result) }
                .onFailure { throwable ->
                    AndroidAgentLogger.warn(
                        "Agent task completion notification failed: type=${throwable.safeLogType()}"
                    )
                }
        }
    }

    private fun postTerminalOverlay(
        run: RuntimeRunRegistry.Run,
        result: AgentRuntimeWire.RunResult,
        completedContext: RuntimeRunRegistry.CompletedContext? = null,
    ) {
        mainHandler.post {
            if (destroyed) return@post
            run.completedContext = completedContext
            val guiState = guiControl.state.value
            if (lastGuiOwnerRunId != run.runId || guiState.userPaused ||
                (guiState.ownerRunId != null && guiState.ownerRunId != run.runId)) return@post
            bindDisplayedRun(run)
            updateKeepScreenOn()
            runCatching {
                if (result.ok) {
                    enterFinalState(
                        overlayHost.overlayState.copy(
                            phase = AgentOverlayPhase.FINISHED,
                            status = AgentOverlayStatus.ResultReady,
                            detailText = result.content.trim().ifBlank { overlayHost.overlayState.detailText },
                        ),
                    )
                } else {
                    val stopped = run.session.controller.isCancelled || isStoppedError(result.error)
                    enterFinalState(
                        AgentOverlayState(
                            phase = AgentOverlayPhase.FAILED,
                            status = if (stopped) {
                                AgentOverlayStatus.Stopped
                            } else {
                                AgentOverlayStatus.RunFailed
                            },
                            detailText = if (stopped) {
                                AppStrings.get(R.string.runtime_err_stopped, LEGACY_STOPPED_ERROR)
                            } else {
                                result.error.orEmpty()
                            },
                        ),
                    )
                }
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_terminal_overlay_failed") {
                    "Agent runtime terminal overlay failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun sendEventTo(
        target: Messenger?,
        event: AgentEvent,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_EVENT)
            msg.data = AgentRuntimeWire.eventToBundle(event)
            target?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_event_delivery_failed") {
                "Agent runtime event delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun dispatchResultIo(block: () -> Unit) {
        try {
            resultIo.execute {
                try { block() } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("runtime_result_io_failed") {
                        "Agent runtime result I/O failed: type=${failure.safeLogType()}"
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            AndroidAgentLogger.info("Agent runtime result delivery deferred after service stop")
        }
    }

    private fun sendResultTo(target: Messenger?, result: AgentRuntimeWire.RunResult) {
        dispatchResultIo { sendResultNow(target, result) }
    }

    private fun sendResultNow(
        target: Messenger?,
        result: AgentRuntimeWire.RunResult,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_RESULT)
            msg.data = AgentRuntimeWire.toBundle(result, cacheDir)
            AgentWireText.send(target, msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_result_delivery_failed") {
                "Agent runtime result delivery failed: type=${throwable.safeLogType()}"
            }
            // 不把传输失败伪装成已交付终态；引用使新客户端保留 outbox，等待完整恢复。
            val fallback = AgentRuntimeWire.RunResult(
                result.runId,
                false,
                "",
                AppStrings.get(
                    R.string.runtime_err_result_transfer_failed,
                    "完整结果传输失败，已保存的历史未删除。请重新打开会话恢复。",
                ),
                contextSnapshotRef = result.runId,
                operation = result.operation,
            )
            try {
                target?.send(Message.obtain(null, AgentRuntimeWire.MSG_RESULT).apply {
                    data = AgentRuntimeWire.toBundle(fallback)
                })
            } catch (deliveryFailure: Exception) {
                AndroidAgentLogger.warnThrottled("runtime_result_failure_notice_undelivered") {
                    "Agent runtime result notice undelivered: type=${deliveryFailure.safeLogType()}"
                }
            }
        }
    }

    private fun sendRequestIngestedTo(
        target: Messenger?,
        runId: String,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_REQUEST_INGESTED)
            msg.data = AgentRuntimeWire.ackBundle(runId)
            target?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_ingest_ack_failed") {
                "Agent runtime ingest acknowledgement failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun sendDrainedResults(replyTo: Messenger?, referencesOnly: Boolean) {
        dispatchResultIo { sendDrainedResultsNow(replyTo, referencesOnly) }
    }

    private fun sendDrainedResultsNow(replyTo: Messenger?, referencesOnly: Boolean) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_DRAIN_RESULTS_RESPONSE)
            msg.data = AgentRuntimeWire.completedRunsToBundle(
                if (referencesOnly) AgentRuntimeResultStore.pendingPage(this) else AgentRuntimeResultStore.list(this).take(8)
            )
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_drain_results_failed") {
                "Agent runtime drain results failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun sendActiveRun(replyTo: Messenger?) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN_RESPONSE)
            val snapshots = runs.snapshots()
            val runId = snapshots.firstOrNull { it.runId == guiControl.state.value.ownerRunId }?.runId
                ?: snapshots.firstOrNull()?.runId.orEmpty()
            msg.data = AgentRuntimeWire.ackBundle(runId)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_active_run_delivery_failed") {
                "Agent runtime active run delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun sendActiveRuns(replyTo: Messenger?) {
        runCatching {
            replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS_RESPONSE).apply {
                data = AgentRuntimeWire.activeRunsToBundle(runs.snapshots())
            })
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_active_runs_delivery_failed") {
                "Agent runtime active runs delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun attachRun(runId: String, replyTo: Messenger?) {
        val session = runs.get(runId)?.session
        val attached = replyTo != null &&
            runId.isNotBlank() &&
            session?.runId == runId &&
            session.attach(
                eventSink = { event -> sendEventTo(replyTo, event) },
                resultSink = { result -> sendResultTo(replyTo, result) },
                onReplayComplete = { sendAttachRunResponse(runId, replyTo, attached = true) },
            )
        if (!attached) sendAttachRunResponse(runId, replyTo, attached = false)
    }

    private fun sendAttachRunResponse(runId: String, replyTo: Messenger?, attached: Boolean) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE)
            msg.data = AgentRuntimeWire.attachRunResponseBundle(runId, attached)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_attach_run_delivery_failed") {
                "Agent runtime attach response failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun persistCompletedRun(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult
    ) {
        val handoff = request.handoff ?: return
        AgentRuntimeResultStore.add(
            this,
            AgentRuntimeWire.CompletedRun(
                handoff = handoff,
                result = result,
                createdAt = System.currentTimeMillis()
            )
        )
    }

    private fun persistArchivedRun(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>
    ) {
        val handoff = request.handoff ?: return
        val archivePayload = AgentExternalArchivePayload.from(handoff.payload) ?: return
        if (!archivePayload.hasArchivableOutput(result.content, result.transcript)) return
        val userImagePreviews = if (
            handoff.source == AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE
        ) {
            request.images
                .asSequence()
                .take(MAX_ARCHIVED_USER_IMAGE_PREVIEWS)
                .mapNotNull { image ->
                    AgentImageCodec.previewFromReference(this, image)?.reference
                }
                .toList()
        } else {
            emptyList()
        }
        AgentRunArchiveStore.add(
            this,
            AgentRunArchiveStore.ArchivedRun(
                handoff = handoff,
                events = events,
                result = result,
                createdAt = System.currentTimeMillis(),
                userImagePreviews = userImagePreviews,
            )
        )
    }

    private fun finishWithFailure(
        message: String,
        replyTo: Messenger? = null,
    ) {
        sendResultTo(
            replyTo,
            AgentRuntimeWire.RunResult(runId = "", ok = false, content = "", error = message),
        )
    }

    private fun requestStop(runId: String?) {
        if (runId == null || runs.get(runId) == null) {
            if (!guiControl.state.value.userPaused && displayedRun?.runId == runId &&
                guiControl.state.value.ownerRunId == null) dismissAndStop()
            return
        }
        cancelRun(runId)
    }

    private fun cancelRun(runId: String) {
        if (runId.isBlank()) return
        val run = runs.get(runId) ?: return
        if (run.preparing) {
            run.session.controller.cancel()
            failBeforeExecution(
                run,
                AppStrings.get(R.string.runtime_err_stopped, LEGACY_STOPPED_ERROR),
            )
            return
        }
        val session = run.session
        if (!session.isTerminal) {
            session.controller.cancel()
            run.overlayState = run.overlayState.copy(status = AgentOverlayStatus.Stopping)
            if (displayedRun === run && !guiControl.state.value.userPaused) overlayHost.overlayState = run.overlayState
            updateKeepScreenOn()
            publishExecutionState()
        }
    }

    private fun steerRun(data: Bundle?, replyTo: Messenger?) {
        if (data == null) {
            sendSteerResponse("", replyTo, accepted = false)
            return
        }
        var runId = ""
        val text = try {
            runId = AgentRuntimeWire.runIdFromBundle(data)
            AgentRuntimeWire.steerTextFromBundle(data).trim()
        } catch (throwable: Throwable) {
            AndroidAgentLogger.warnThrottled("runtime_invalid_steer_request") {
                "Agent runtime rejected invalid steer request: type=${throwable.safeLogType()}"
            }
            ""
        } finally {
            AgentWireText.close(data)
        }
        val run = runId.takeIf(String::isNotBlank)?.let(runs::get)
        val event = if (run != null && text.isNotBlank()) run.supplement(text) else null
        if (run == null || event == null) {
            sendSteerResponse(runId, replyTo, accepted = false)
            return
        }
        AndroidAgentLogger.info(
            "Agent runtime supplement received: index=${event.index}, chars=${event.text.length}"
        )
        run.overlayState = run.overlayState.applyEvent(event)
        if (displayedRun === run && guiControl.state.value.ownerRunId == run.runId && !guiControl.state.value.userPaused) {
            overlayHost.overlayState = run.overlayState
        }
        sendSteerResponse(runId, replyTo, accepted = true, supplementIndex = event.index)
    }

    private fun sendSteerResponse(
        runId: String,
        replyTo: Messenger?,
        accepted: Boolean,
        supplementIndex: Int = 0,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_STEER_RESPONSE)
            msg.data = AgentRuntimeWire.steerResponseBundle(runId, accepted, supplementIndex)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_steer_response_delivery_failed") {
                "Agent runtime steer response failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun requestPause(runId: String?) {
        if (runId != null) guiControl.pauseForUser(runId)
    }

    private fun requestResume() {
        guiControl.resumeForUser()
    }

    /**
     * 对话页的引导发送：只把补充交给聊天运行，不碰悬浮胶囊的输入模式。
     * 运行已进入终态或不是聊天任务时返回 false，让入口退回排队。
     */
    private fun supplementChatRun(runId: String, text: String): Boolean {
        val supplementText = text.trim()
        if (runId.isBlank() || supplementText.isBlank()) return false
        val active = runs.get(runId) ?: return false
        val event = active.supplement(supplementText) ?: return false
        AndroidAgentLogger.info(
            "Agent runtime chat supplement accepted: index=${event.index}, chars=${event.text.length}"
        )
        return true
    }

    private fun requestSupplement(runId: String?, text: String) {
        val supplementText = text.trim()
        if (supplementText.isBlank()) return
        val run = displayedRun?.takeIf { it.runId == runId } ?: return
        if (guiControl.state.value.userPaused && guiControl.state.value.ownerRunId == null) return
        overlayHost.setCapsuleInputMode(focusable = false)
        runs.get(run.runId)?.let { active ->
            val event = active.supplement(supplementText)
            if (event == null) {
                if (!active.session.isTerminal) {
                    overlayHost.overlayState = overlayHost.overlayState.copy(
                        status = AgentOverlayStatus.Finishing,
                    )
                    return
                }
            } else {
                AndroidAgentLogger.info(
                    "Agent runtime supplement received: index=${event.index}, chars=${event.text.length}"
                )
                active.overlayState = active.overlayState.applyEvent(event)
                overlayHost.overlayState = active.overlayState
                return
            }
        }

        val completed = run.completedContext ?: return
        if (completed.request.operation != AgentRuntimeWire.OP_CHAT ||
            completed.request.handoff?.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
            overlayHost.overlayState = overlayHost.overlayState.copy(status = AgentOverlayStatus.ContinuationUnavailable)
            return
        }
        val continuationRequest = AgentContinuationBuilder.build(
            request = completed.request,
            response = completed.response,
            supplement = supplementText,
        )
        startRun(continuationRequest)
    }

    private fun ensureOverlayVisible() {
        overlayHost.showAmbient()
    }

    private fun syncActiveRunOverlayVisibility(run: RuntimeRunRegistry.Run?) {
        if (AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
                handoffSource = run?.request?.handoff?.source,
                etaUiInForeground = MainActivity.isInForeground,
                virtualDisplayActive = overlayHost.virtualDisplayActive,
            )
        ) {
            removeAmbientWindows()
        } else {
            ensureOverlayVisible()
        }
    }

    private fun handleEtaUiVisibilityChanged() {
        if (destroyed) return
        val run = displayedRun ?: return
        val suppress = AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
            handoffSource = run.request.handoff?.source,
            etaUiInForeground = MainActivity.isInForeground,
            virtualDisplayActive = overlayHost.virtualDisplayActive,
        )
        if (overlayHost.isResultCardVisible) {
            if (suppress) dismissResult(run)
            return
        }
        val guiState = guiControl.state.value
        val activeGuiRun = guiState.userPaused || (guiState.ownerRunId == run.runId && !run.session.isTerminal)
        if (!activeGuiRun) return
        if (suppress) {
            removeAmbientWindows()
        } else {
            overlayHost.overlayState = run.overlayState
            ensureOverlayVisible()
        }
        publishExecutionState()
    }

    private fun updateKeepScreenOn() {
        val enabled = !destroyed &&
            Prefs.isEnabled(Prefs.Keys.AGENT_KEEP_SCREEN_ON_ENABLED) &&
            runs.all().any { run ->
                !run.session.isTerminal &&
                    !run.session.controller.isCancelled &&
                    !run.session.controller.isPaused &&
                    !isSilentBackgroundRun(run.request)
            }
        setKeepScreenOn(enabled)
    }

    private fun applyGuiControlState(guiState: GuiControlCoordinator.State) {
        if (destroyed) return
        val owner = guiState.ownerRunId?.let(runs::get)
        if (owner != null && displayedRun !== owner) {
            bindDisplayedRun(owner)
            AgentHapticFeedback.perform(this, AgentHapticFeedback.Type.RUN_STARTED)
        }
        when {
            guiState.userPaused -> {
                overlayHost.overlayState = (owner?.overlayState ?: AgentOverlayState.Initial).copy(
                    phase = AgentOverlayPhase.PAUSED,
                    status = AgentOverlayStatus.Paused,
                    detailText = AppStrings.get(R.string.runtime_detail_gui_paused, "手机操作已暂停"),
                )
                owner?.overlayState = overlayHost.overlayState
                syncActiveRunOverlayVisibility(owner ?: displayedRun)
            }
            owner != null -> {
                if (owner.overlayState.phase == AgentOverlayPhase.PAUSED) {
                    owner.overlayState = owner.overlayState.copy(
                        phase = AgentOverlayPhase.RUNNING,
                        status = AgentOverlayStatus.Continuing,
                        detailText = "",
                    )
                }
                overlayHost.overlayState = owner.overlayState
                syncActiveRunOverlayVisibility(owner)
            }
            else -> removeAmbientWindows()
        }
        updateKeepScreenOn()
        publishExecutionState()
    }

    private fun bindDisplayedRun(run: RuntimeRunRegistry.Run) {
        if (displayedRun === run) return
        removeOverlayWindows()
        displayedRun?.completedContext = null
        displayedRun = run
        overlayHost.resetExpansion()
    }

    private fun publishExecutionState() {
        val guiState = guiControl.state.value
        val activeRuns = runs.all().filterNot { it.session.isTerminal }
        val visibleRuns = activeRuns.filterNot { isSilentBackgroundRun(it.request) }
        val owner = activeRuns.firstOrNull { it.runId == guiState.ownerRunId }
        val targetRun = owner ?: visibleRuns.firstOrNull() ?: activeRuns.firstOrNull()
        val allActiveRunsSilent = activeRuns.isNotEmpty() && visibleRuns.isEmpty() && owner == null
        val status = if (owner != null && guiState.userPaused) {
            AgentOverlayStatus.Paused
        } else {
            targetRun?.overlayState?.status
        }
        val handoff = targetRun?.request?.handoff
        val conversationId = handoff
            ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }
            .orEmpty()
        val archive = handoff
            ?.takeIf { it.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { item -> AgentExternalArchivePayload.from(item.payload)?.conversationKey?.let { item.source to it } }
        // GUI 任务运行期把被操作的应用报给执行通知：原子岛文案换成「正在进行 GUI 任务」，
        // 左侧挂该应用的图标。读不到包名（无障碍没起、屏里还没窗口）就只显示文案。
        val guiRunActive = owner != null && !owner.session.isTerminal
        val guiTargetPackage = if (guiRunActive) {
            runCatching { AgentAccessibilityService.current()?.currentPackageName() }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != packageName }
                ?: VirtualScreenCoordinator.displayState.value
                    ?.packages?.firstOrNull { it != packageName }.orEmpty()
        } else {
            null
        }
        AgentExecutionService.updateRunStatus(
            this,
            if (allActiveRunsSilent) null else status,
            activeRunCount = if (allActiveRunsSilent) 0 else visibleRuns.size.coerceAtLeast(if (owner != null) 1 else 0),
            conversationId = conversationId,
            archivedSource = archive?.first.orEmpty(),
            archivedKey = archive?.second.orEmpty(),
            taskTitle = targetRun?.request?.let(::executionTaskTitle).orEmpty(),
            suppressLiveUpdate = suppressLiveUpdate,
        )
    }

    /** 定时任务用任务名；其余运行用当前模型名（优先显示名，回退模型 ID）。 */
    private fun executionTaskTitle(request: AgentRuntimeWire.RunRequest): String {
        val scheduledName = scheduledRunContext(request)?.taskName?.let(::executionTaskSummary).orEmpty()
        if (scheduledName.isNotEmpty()) return scheduledName
        return executionModelLabel(request.config.modelDisplayName, request.config.model)
    }

    private fun isSilentBackgroundRun(request: AgentRuntimeWire.RunRequest): Boolean =
        request.handoff?.source == AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE ||
            isSilentScheduledRun(request)

    private fun isSilentScheduledRun(request: AgentRuntimeWire.RunRequest): Boolean =
        scheduledRunContext(request)?.showRunningNotification == false

    private fun scheduledRunContext(request: AgentRuntimeWire.RunRequest): ScheduledTaskRunContext? {
        val handoff = request.handoff ?: return null
        if (handoff.source != AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE) return null
        return AgentExternalArchivePayload.from(handoff.payload)
            ?.adapterPayload
            ?.let(ScheduledTaskRunContext::fromAdapterPayload)
            ?: return false
        return !scheduled.showRunningNotification
    }

    @SuppressLint("WakelockTimeout")
    private fun setKeepScreenOn(enabled: Boolean) {
        keepScreenOnState.value = enabled
        overlayHost.setKeepScreenOn(enabled)
        if (enabled) {
            val wakeLock = screenWakeLock ?: runCatching {
                @Suppress("DEPRECATION")
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, WAKE_LOCK_TAG)
                    ?.apply { setReferenceCounted(false) }
            }.getOrNull()?.also { screenWakeLock = it }
            if (wakeLock != null && !wakeLock.isHeld) {
                runCatching { wakeLock.acquire() }
            }
        } else {
            screenWakeLock?.let { wakeLock ->
                if (wakeLock.isHeld) runCatching { wakeLock.release() }
            }
        }
    }

    private fun openEtaFromResult(run: RuntimeRunRegistry.Run?) {
        val handoff = run?.request?.handoff
        val conversationId = handoff
            ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }
            ?.takeIf(String::isNotBlank)
        val archive = handoff
            ?.takeIf { it.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { item -> AgentExternalArchivePayload.from(item.payload)?.conversationKey?.let { item.source to it } }
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply {
                when {
                    conversationId != null -> {
                        action = MainActivity.ACTION_OPEN_CONVERSATION_ID
                        putExtra(MainActivity.EXTRA_CONVERSATION_ID, conversationId)
                    }
                    archive != null -> {
                        action = MainActivity.ACTION_OPEN_ARCHIVED_CONVERSATION
                        putExtra(MainActivity.EXTRA_HANDOFF_SOURCE, archive.first)
                        putExtra(MainActivity.EXTRA_CONVERSATION_KEY, archive.second)
                    }
                }
            }
        val options = ActivityOptions.makeBasic().apply {
            pendingIntentBackgroundActivityStartMode = conversationHandoffStartMode()
        }
        val launched = runCatching {
            PendingIntent.getActivity(
                this, RESULT_OPEN_REQUEST_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ).send(this, 0, null, null, null, null, options.toBundle())
        }
        if (launched.isFailure) {
            AndroidAgentLogger.warn("Agent runtime result open failed: type=${launched.exceptionOrNull()?.safeLogType()}")
            return
        }
        dismissResult(run)
    }

    private fun dismissResult(run: RuntimeRunRegistry.Run?) {
        if (run != null && displayedRun === run && lastGuiOwnerRunId == run.runId &&
            guiControl.state.value.ownerRunId == null && !guiControl.state.value.userPaused) dismissAndStop()
    }

    private fun enterFinalState(finalState: AgentOverlayState) {
        overlayHost.overlayState = finalState

        val run = displayedRun
        if (AgentOverlayVisibilityPolicy.shouldShowResultCard(
                hasExecutedForegroundTool = run?.hasExecutedForegroundTool == true,
                handoffSource = run?.request?.handoff?.source,
                etaUiInForeground = MainActivity.isInForeground,
            )
        ) {
            // 撤掉胶囊和边缘光，改显半屏结果卡片；无交互时由卡片自身延时退场并回调关闭
            overlayHost.resetExpansion()
            removeAmbientWindows()
            // 卡片只在"这一轮动作真的落在用户看得见的那块屏"时出现：代理在虚拟屏里跑完的活，
            // 不该把结果卡片弹到用户主屏上（2026-10-25 他问的「它在虚拟屏操作，它在我主屏显示这个弹窗是什么意思」）。
            // 降载到主屏的那一轮不一样：迁移那一刻浮层已经跟着挂回主屏，卡片照常出现。
            val parkedOnMain = VirtualScreenCoordinator.displayState.value?.parked == true
            publishExecutionState()
            if (overlayHost.virtualDisplayActive && !parkedOnMain) {
                AndroidAgentLogger.info("Agent runtime result card skipped: run worked on virtual display")
            } else if (!overlayHost.showResultCard()) {
                dismissAndStop()
            }
            mainHandler.removeCallbacksAndMessages(hideToken)
        } else {
            dismissAndStop()
        }
    }

    private fun removeAmbientWindows() {
        overlayHost.removeAmbientWindows()
    }

    private fun dismissAndStop() {
        // stopSelf 不会销毁仍被客户端绑定的服务；窗口关闭后不再保留完整请求与结果历史。
        displayedRun?.completedContext = null
        displayedRun = null
        PetMoodBus.publishIdle()
        removeOverlayWindows()
        if (runs.all().isEmpty() && !guiControl.state.value.userPaused) {
            VirtualDisplayController.release(this)
            stopSelf()
        }
    }

    private fun removeOverlayWindows() {
        mainHandler.removeCallbacksAndMessages(hideToken)
        overlayHost.removeAllWindows()
    }

    private fun isMessageSenderAllowed(msg: Message): Boolean {
        val uid = msg.sendingUid
        if (uid == Process.myUid()) return true
        val packages = runCatching {
            packageManager.getPackagesForUid(uid)
        }.getOrNull().orEmpty()
        // 只认系统预装的入口应用：同名包可被普通应用抢占安装，单看包名等于没有信任边界。
        return packages.any { packageName ->
            packageName in ModuleConfig.AGENT_RUNTIME_ENTRY_PACKAGES && isSystemPackage(packageName, uid)
        }
    }

    private fun isSystemPackage(packageName: String, uid: Int): Boolean = runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        info.uid == uid && (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
    }.getOrDefault(false)

    private fun isNightMode(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun isStoppedError(error: String?): Boolean {
        if (error.isNullOrBlank()) return false
        return error == LEGACY_STOPPED_ERROR ||
            error == SYNTHETIC_STOPPED_ERROR ||
            error == "Stopped" ||
            error == AppStrings.get(R.string.runtime_err_stopped, LEGACY_STOPPED_ERROR)
    }

    private fun currentRuntimePermissions(): AgentRuntimePolicy.Permissions =
        AgentRuntimePolicy.permissions(
            Prefs.localAgentPreferences()
        )

    companion object {
        @Volatile
        private var activeInstance: AgentRuntimeService? = null

        // 有活跃任务且开启常亮开关时为 true；同步投影到 App 前台窗口、悬浮窗并持有屏幕唤醒锁。
        private val keepScreenOnState = MutableStateFlow(false)
        val keepScreenOn = keepScreenOnState.asStateFlow()

        private val backgroundWakeupStartedState = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val backgroundWakeupStarted = backgroundWakeupStartedState.asSharedFlow()

        internal fun deliverBackgroundNotice(
            conversationId: String,
            notice: String,
        ): BackgroundJobWakeupCoordinator.ActiveRunDelivery {
            val instance = activeInstance ?: return BackgroundJobWakeupCoordinator.ActiveRunDelivery.NO_ACTIVE_RUN
            if (instance.destroyed) return BackgroundJobWakeupCoordinator.ActiveRunDelivery.NO_ACTIVE_RUN
            val active = instance.runs.all().firstOrNull { run ->
                run.conversationId == conversationId &&
                    run.request.operation == AgentRuntimeWire.OP_CHAT &&
                    run.request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
            } ?: return BackgroundJobWakeupCoordinator.ActiveRunDelivery.NO_ACTIVE_RUN
            if (active.isEnding) return BackgroundJobWakeupCoordinator.ActiveRunDelivery.RUN_ENDING
            val event = active.supplement(notice, displayInUi = false)
                ?: return BackgroundJobWakeupCoordinator.ActiveRunDelivery.RUN_ENDING
            AndroidAgentLogger.info(
                "Agent runtime background job notice injected: index=${event.index}, chars=${event.text.length}",
            )
            return BackgroundJobWakeupCoordinator.ActiveRunDelivery.DELIVERED
        }

        internal fun onEtaUiVisibilityChanged() {
            val instance = activeInstance ?: return
            instance.mainHandler.post { instance.handleEtaUiVisibilityChanged() }
        }

        private const val ACTION_KEEP_ALIVE = "io.github.mangi.eta.agent.runtime.KEEP_ALIVE"
        private const val WAKE_LOCK_TAG = "Eta:AgentRun"
        private const val LEGACY_STOPPED_ERROR = "已停止"
        private const val SYNTHETIC_STOPPED_ERROR = "eta_status:stopped"
        private const val HIDE_DELAY_MS = 2_500L
        private const val RESULT_REVIEW_DELAY_MS = 120_000L
        private const val RESULT_OPEN_REQUEST_CODE = 1108
        private const val MAX_ARCHIVED_USER_IMAGE_PREVIEWS = 4
        /**
         * 兜底帧的节拍，和观看页的 `SCREENCAP_FRAME_INTERVAL_MS` 对齐。
         *
         * 这不是后台心跳：只在前台画布展开、推流主路不在时才跑；两条路同时开着才是抢读屏。
         */
        private const val ADB_FRAME_INTERVAL_MS = 1_500L
    }

    internal class RuntimeConfigUnavailableException : IllegalStateException()
}

/**
 * 准备阶段失败的可见归因。诊断日志按异常类型节流，同一原因只留头一条，
 * 固定串会让用户报障时分不清是图片读不到、模型没配置还是别的，因此兜底分支带上异常类型名。
 */
internal fun runtimePreparationFailureMessage(throwable: Throwable): String = when (throwable) {
    is AgentRuntimeImageTransfer.ImageTransferException ->
        throwable.message ?: AppStrings.get(
            R.string.runtime_err_read_image_failed,
            "Agent Runtime 无法读取图片",
        )
    is AgentRuntimeService.RuntimeConfigUnavailableException ->
        AppStrings.get(
            R.string.runtime_err_no_model_configured,
            "请先在 Eta 中配置可用的模型",
        )
    else -> AppStrings.get(
        R.string.runtime_err_prepare_failed,
        "Agent Runtime 无法准备请求",
    ) + "（${throwable.safeLogType()}）"
}
