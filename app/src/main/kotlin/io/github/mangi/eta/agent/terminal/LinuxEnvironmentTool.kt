package io.github.mangi.eta.agent.terminal

import android.content.Context
import io.github.mangi.eta.agent.runtime.AgentExecutionService
import io.github.mangi.eta.agent.mcp.BuiltinJadxMcp
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfileInstaller
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.PackageProfileInstallResult
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfile
import io.github.mangi.eta.agent.terminal.linux.DebianInstallResult
import io.github.mangi.eta.agent.terminal.linux.DebianEnvironmentInstaller
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfiles
import io.github.mangi.eta.agent.terminal.linux.linuxApkAnalysisReady
import io.github.mangi.eta.agent.terminal.linux.ApkAnalysisInstallResult
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentInstaller
import io.github.mangi.eta.agent.terminal.linux.LinuxApkAnalysisInstaller
import io.github.mangi.eta.agent.terminal.linux.linuxPackageProfileReady
import io.github.mangi.eta.agent.terminal.linux.AlpineInstallResult
import io.github.mangi.eta.agent.terminal.linux.PackageProfileFailureDetail

/**
 * Linux 环境可安装的组件；`profile` 只对包档有值。
 * `RUNTIME` 是精选运行时的安装任务，必须带 family 与 version，所以不进 schema 的 target 枚举。
 */
internal enum class LinuxEnvironmentTarget(
    val wireName: String,
    val profile: LinuxPackageProfile?,
    val publiclyInstallable: Boolean = true,
) {
    BASE("base", null),
    COMMON_TOOLS("common_tools", null),
    TOOLCHAIN("toolchain", LinuxPackageProfiles.TOOLCHAIN),
    PYTHON("python", LinuxPackageProfiles.PYTHON),
    NODE("node", LinuxPackageProfiles.NODE),
    SSH("ssh", LinuxPackageProfiles.SSH),
    KIMI("kimi", LinuxPackageProfiles.KIMI),
    WINDOWS_CROSS("windows_cross", LinuxPackageProfiles.WINDOWS_CROSS),
    LINUX_X86_CROSS("linux_x86_cross", LinuxPackageProfiles.LINUX_X86_CROSS),
    UI_PREVIEW("ui_preview", LinuxPackageProfiles.UI_PREVIEW),
    UI_GTK("ui_gtk", LinuxPackageProfiles.UI_GTK),
    UI_QT("ui_qt", LinuxPackageProfiles.UI_QT),
    WEB_UI("web_ui", LinuxPackageProfiles.WEB_UI),
    APK_ANALYSIS("apk_analysis", null),
    RUNTIME("runtime", null, publiclyInstallable = false),
    ;

    companion object {
        fun parse(raw: String): LinuxEnvironmentTarget? =
            entries.firstOrNull { it.wireName == raw.trim().lowercase() }
    }
}

internal enum class LinuxEnvironmentInstallState(val wireName: String) {
    RUNNING("running"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    CANCELLED("cancelled"),
}

internal class LinuxEnvironmentInstallJob(
    val id: String,
    val target: LinuxEnvironmentTarget,
    val distribution: LinuxDistribution,
    val runtime: RuntimeVersion? = null,
) {
    val startedAt: Long = System.currentTimeMillis()
    @Volatile var state: LinuxEnvironmentInstallState = LinuxEnvironmentInstallState.RUNNING
    @Volatile var step: String? = null
    @Volatile var stage: String? = null
    @Volatile var downloadedBytes: Long = 0
    @Volatile var totalBytes: Long = 0
    @Volatile var finishedAt: Long? = null
    @Volatile var failureCode: String? = null
    @Volatile var failureMessage: String? = null
    @Volatile var failureStage: String? = null
    @Volatile var failureDetail: PackageProfileFailureDetail? = null
    @Volatile var cancelRequested: Boolean = false

    fun progress(stage: String, downloaded: Long = 0, total: Long = 0) {
        this.stage = stage
        this.downloadedBytes = downloaded
        this.totalBytes = total
    }

    fun finish(state: LinuxEnvironmentInstallState, code: String? = null, message: String? = null) {
        failureCode = code
        failureMessage = message
        finishedAt = System.currentTimeMillis()
        this.state = state
    }

    fun toJson(): JSONObject = JSONObject()
        .put("job_id", id)
        .put("profile", target.wireName)
        .put("runtime", runtime?.family ?: JSONObject.NULL)
        .put("runtime_version", runtime?.version ?: JSONObject.NULL)
        .put("distribution", distribution.wireName)
        .put("state", state.wireName)
        .put("step", step ?: JSONObject.NULL)
        .put("stage", stage ?: JSONObject.NULL)
        .put("started_at", startedAt)
        .put("finished_at", finishedAt ?: JSONObject.NULL)
        .put("downloaded_bytes", downloadedBytes)
        .put("total_bytes", totalBytes)
        .put("progress_percent", if (totalBytes > 0) (downloadedBytes * 100 / totalBytes).coerceIn(0, 100) else JSONObject.NULL)
        .put("failure", failureJson())
        .put("cancel_requested", cancelRequested)

    private fun failureJson(): Any {
        val code = failureCode ?: return JSONObject.NULL
        return JSONObject()
            .put("code", code)
            .put("message", failureMessage.orEmpty())
            .put("failure_stage", failureStage ?: JSONObject.NULL)
            .put("failure", failureDetailJson())
    }

    private fun failureDetailJson(): Any {
        val detail = failureDetail ?: return JSONObject.NULL
        return JSONObject()
            .put("step", detail.step)
            .put("cause", detail.cause)
            .put("exit_code", detail.exitCode ?: JSONObject.NULL)
            .put("reason", detail.reason ?: JSONObject.NULL)
            .put("window_seconds", detail.windowSeconds)
            .put("elapsed_ms", detail.elapsedMs)
            .put("output_chars", detail.outputChars)
    }
}

internal sealed interface LinuxEnvironmentStart {
    data class Started(val job: LinuxEnvironmentInstallJob) : LinuxEnvironmentStart
    data class Busy(val job: LinuxEnvironmentInstallJob) : LinuxEnvironmentStart
    data class Rejected(val code: String, val message: String) : LinuxEnvironmentStart
}

/**
 * 进程内唯一的安装宿主。
 *
 * 安装会下载几十到几百 MB 并跑几分钟，工具调用不能阻塞到这个量级；所以 `install` 只登记任务并立即返回，
 * 后台协程持有前台服务租约继续跑，`wait` 用条件变量等它。任务同一时刻只允许一个：底层安装器的互斥锁
 * 是静态的，多任务叠在一起只会让调用方误以为两条都在推进。
 */
internal object LinuxEnvironmentInstallHost {
    private const val TOOL = "linux_environment"
    private const val PRECHECK_STAGE = "precheck"
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val sequence = AtomicLong()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var current: LinuxEnvironmentInstallJob? = null
    @Volatile private var last: LinuxEnvironmentInstallJob? = null

    fun latest(): LinuxEnvironmentInstallJob? = current ?: last

    fun start(
        context: Context,
        distribution: LinuxDistribution,
        target: LinuxEnvironmentTarget,
        runtime: RuntimeVersion? = null,
    ): LinuxEnvironmentStart {
        val appContext = context.applicationContext
        if (target == LinuxEnvironmentTarget.RUNTIME && runtime == null) {
            return LinuxEnvironmentStart.Rejected("INVALID_RUNTIME", "安装运行时需要给出 runtime 与 runtime_version")
        }
        lock.withLock {
            current?.takeIf { it.state == LinuxEnvironmentInstallState.RUNNING }?.let {
                return LinuxEnvironmentStart.Busy(it)
            }
            val job = LinuxEnvironmentInstallJob(
                id = "install-${sequence.incrementAndGet()}",
                target = target,
                distribution = distribution,
                runtime = runtime,
            )
            current = job
            var run: Job? = null
            val leased = AgentExecutionService.acquire(
                appContext,
                "linux-environment:${job.id}",
            ) {
                job.cancelRequested = true
                run?.cancel()
            }
            if (!leased) {
                current = null
                job.finish(
                    LinuxEnvironmentInstallState.FAILED,
                    "BACKGROUND_START_NOT_ALLOWED",
                    "系统未允许启动后台安装，请返回 Eta 后重试",
                )
                last = job
                return LinuxEnvironmentStart.Rejected(
                    "BACKGROUND_START_NOT_ALLOWED",
                    "系统未允许启动后台安装，请返回 Eta 后重试",
                )
            }
            run = scope.launch {
                try {
                    runJob(appContext, job)
                } catch (cancellation: CancellationException) {
                    if (job.state == LinuxEnvironmentInstallState.RUNNING) {
                        job.finish(LinuxEnvironmentInstallState.CANCELLED, "CANCELLED", "安装已停止；已写入的就绪标记保持不变")
                    }
                } catch (failure: Throwable) {
                    AndroidAgentLogger.warn(
                        "Linux environment install failed: profile=${job.target.wireName} type=${failure.safeLogType()}",
                    )
                    if (job.state == LinuxEnvironmentInstallState.RUNNING) {
                        job.finish(
                            LinuxEnvironmentInstallState.FAILED,
                            "INSTALL_ERROR",
                            failure.message ?: "安装过程未完成",
                        )
                    }
                } finally {
                    AgentExecutionService.release("linux-environment:${job.id}")
                    lock.withLock {
                        if (current === job) current = null
                        last = job
                        changed.signalAll()
                    }
                }
            }
            return LinuxEnvironmentStart.Started(job)
        }
    }

    fun waitFor(jobId: String?, timeoutMs: Long): JSONObject = lock.withLock {
        val job = when {
            jobId.isNullOrBlank() -> current ?: last
            else -> current?.takeIf { it.id == jobId } ?: last?.takeIf { it.id == jobId }
        } ?: return JSONObject()
            .put("ok", false)
            .put("tool", TOOL)
            .put("code", "JOB_NOT_FOUND")
            .put("message", "未找到安装任务；省略 job_id 时只保留最近一次安装")

        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(0, 60_000))
        while (job.state == LinuxEnvironmentInstallState.RUNNING) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            changed.awaitNanos(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(200)))
        }
        base("wait")
            .put("wait_timed_out", job.state == LinuxEnvironmentInstallState.RUNNING)
            .put("job", job.toJson())
    }

    fun status(context: Context, distribution: LinuxDistribution): JSONObject {
        val layout = EnvironmentLayout(context, distribution)
        val targets = JSONArray(
            LinuxEnvironmentTarget.entries.filter { it != LinuxEnvironmentTarget.RUNTIME }.map { target ->
                JSONObject()
                    .put("profile", target.wireName)
                    .put("installed", layout.ready(target))
                    .put("supported", target.profile?.supports(distribution) ?: true)
                    .put("requires", JSONArray(requiresOf(target)))
            },
        )
        val result = base("status")
            .put("distribution", distribution.wireName)
            .put("backend", layout.backend.wireName)
            .put("environment_ready", layout.ready(LinuxEnvironmentTarget.BASE))
            .put("common_tools_ready", layout.ready(LinuxEnvironmentTarget.COMMON_TOOLS))
            .put("targets", targets)
        result.put("runtimes", runtimeStatusJson(context, distribution))
        result.put("package_installations", LinuxPackageInstallLog.recentJson(layout.rootfs))
        latest()?.let { result.put("job", it.toJson()) }
        return result
    }

    /** 精选运行时的已装/当前版本与可装版本，与 `linux_environment` 的 status 同一份事实。 */
    private fun runtimeStatusJson(context: Context, distribution: LinuxDistribution): JSONArray {
        val installer = RuntimeInstaller(context, distribution)
        return JSONArray(
            RuntimeCatalog.families.map { family ->
                JSONObject()
                    .put("family", family.id)
                    .put("current", installer.currentVersion(family.id) ?: JSONObject.NULL)
                    .put("installed", JSONArray(installer.installedVersions(family.id)))
                    .put(
                        "versions",
                        JSONArray(
                            family.versions.map { version ->
                                JSONObject()
                                    .put("version", version.version)
                                    .put("download_bytes", version.downloadBytes)
                                    .put("installed", installer.isInstalled(version))
                            },
                        ),
                    )
            },
        )
    }

    fun failure(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("tool", TOOL)
        .put("code", code)
        .put("message", message)

    private fun base(action: String): JSONObject =
        JSONObject().put("ok", true).put("tool", TOOL).put("action", action)

    private fun requiresOf(target: LinuxEnvironmentTarget): List<String> = when (target) {
        LinuxEnvironmentTarget.BASE -> emptyList()
        LinuxEnvironmentTarget.COMMON_TOOLS, LinuxEnvironmentTarget.TOOLCHAIN,
        LinuxEnvironmentTarget.PYTHON, LinuxEnvironmentTarget.NODE, LinuxEnvironmentTarget.SSH,
        LinuxEnvironmentTarget.WINDOWS_CROSS, LinuxEnvironmentTarget.LINUX_X86_CROSS,
        LinuxEnvironmentTarget.UI_PREVIEW,
        LinuxEnvironmentTarget.APK_ANALYSIS, LinuxEnvironmentTarget.RUNTIME,
        -> listOf("base")
        LinuxEnvironmentTarget.KIMI, LinuxEnvironmentTarget.WEB_UI -> listOf("node")
        LinuxEnvironmentTarget.UI_GTK, LinuxEnvironmentTarget.UI_QT -> listOf("toolchain", "ui_preview")
    }

    private suspend fun runJob(context: Context, job: LinuxEnvironmentInstallJob) {
        val layout = EnvironmentLayout(context, job.distribution)
        val runtimeInstaller = job.runtime?.let { RuntimeInstaller(context, job.distribution) }
        val plan = installPlanFor(job.target)
        // 目标或任一前置在当前发行版没有规格时，整个计划注定失败；必须在任何下载前拒绝，
        // 否则会先装完一长串依赖才在最后一步报错，且错误点名的是依赖而不是用户请求的组件。
        val unsupported = unsupportedProfileFor(job.target, job.distribution)
        if (unsupported != null) {
            val message = unsupportedDistributionReason(unsupported, job.distribution) + "；未执行任何安装"
            job.failureStage = PRECHECK_STAGE
            job.finish(LinuxEnvironmentInstallState.FAILED, "UNSUPPORTED_DISTRIBUTION", message)
            AndroidAgentLogger.info(
                "Linux environment install: profile=${job.target.wireName} distribution=${job.distribution.wireName} " +
                    "step=$PRECHECK_STAGE outcome=failed code=UNSUPPORTED_DISTRIBUTION unsupported=${unsupported.id}",
            )
            return
        }
        var installed = false
        for (step in plan) {
            if (job.cancelRequested) throw CancellationException("安装已停止")
            val already = if (step == LinuxEnvironmentTarget.RUNTIME) {
                runtimeInstaller?.isInstalled(job.runtime) == true
            } else {
                layout.ready(step)
            }
            if (already) {
                installed = installed || step == job.target
                continue
            }
            job.step = step.wireName
            job.stage = null
            val failure = installStep(context, job, step)
            if (failure != null) {
                job.failureStage = failure.stage ?: step.wireName
                job.failureDetail = failure.detail
                job.finish(LinuxEnvironmentInstallState.FAILED, failure.code, failure.message)
                AndroidAgentLogger.info(
                    "Linux environment install: profile=${job.target.wireName} distribution=${job.distribution.wireName} " +
                        "step=${step.wireName} outcome=failed code=${failure.code}",
                )
                return
            }
            job.stage = "complete"
            installed = installed || step == job.target
        }
        if (job.cancelRequested) throw CancellationException("安装已停止")
        job.finish(
            LinuxEnvironmentInstallState.SUCCEEDED,
            null,
            when {
                job.runtime != null && installed ->
                    "已安装 ${job.runtime.family} ${job.runtime.version}（${job.distribution.wireName}）"
                job.runtime != null ->
                    "${job.runtime.family} ${job.runtime.version} 已就绪（${job.distribution.wireName}）"
                installed || job.target.profile == null ->
                    "已安装 ${job.target.wireName}（${job.distribution.wireName}）"
                else -> "${job.target.wireName} 已就绪（${job.distribution.wireName}）"
            },
        )
        AndroidAgentLogger.info(
            "Linux environment install: profile=${job.target.wireName} distribution=${job.distribution.wireName} outcome=succeeded",
        )
    }

    private data class StepFailure(
        val code: String,
        val message: String,
        val stage: String? = null,
        val detail: PackageProfileFailureDetail? = null,
    )

    private suspend fun installStep(
        context: Context,
        job: LinuxEnvironmentInstallJob,
        target: LinuxEnvironmentTarget,
    ): StepFailure? = when (target) {
        LinuxEnvironmentTarget.BASE -> when (job.distribution) {
            LinuxDistribution.ALPINE -> baseFailure(AlpineEnvironmentInstaller(context).installBase { progress ->
                job.progress(progress.stage.name.lowercase(), progress.downloadedBytes, progress.totalBytes)
            })
            LinuxDistribution.DEBIAN -> baseFailure(DebianEnvironmentInstaller(context).installBase { progress ->
                job.progress(progress.stage.name.lowercase(), progress.downloadedBytes, progress.totalBytes)
            })
        }
        LinuxEnvironmentTarget.COMMON_TOOLS -> when (job.distribution) {
            LinuxDistribution.ALPINE -> baseFailure(AlpineEnvironmentInstaller(context).installTools { progress ->
                job.progress(progress.stage.name.lowercase(), progress.downloadedBytes, progress.totalBytes)
            })
            LinuxDistribution.DEBIAN -> baseFailure(DebianEnvironmentInstaller(context).installTools { progress ->
                job.progress(progress.stage.name.lowercase(), progress.downloadedBytes, progress.totalBytes)
            })
        }
        LinuxEnvironmentTarget.APK_ANALYSIS -> {
            val result = LinuxApkAnalysisInstaller(context, job.distribution).install { progress ->
                job.progress(progress.stage.name.lowercase(), progress.downloadedBytes, progress.totalBytes)
            }
            if (result is ApkAnalysisInstallResult.Installed || result is ApkAnalysisInstallResult.AlreadyReady) {
                runCatching { BuiltinJadxMcp.seedIfNeeded(context) }
            }
            apkFailure(result)
        }
        LinuxEnvironmentTarget.RUNTIME -> runtimeFailure(
            job.runtime,
            job.runtime?.let { runtime ->
                RuntimeInstaller(context, job.distribution).install(runtime) { progress ->
                    job.progress(progress.stage.name.lowercase(), progress.downloadedBytes, progress.totalBytes)
                }
            } ?: RuntimeInstallResult.EnvironmentNotReady,
        )
        else -> {
            val profile = requireNotNull(target.profile)
            profileFailure(
                target,
                profile,
                job.distribution,
                LinuxPackageProfileInstaller(
                    context = context,
                    distribution = job.distribution,
                    profile = profile,
                ).install { progress ->
                    job.progress(progress.stage.name.lowercase(), progress.downloadedBytes, progress.totalBytes)
                },
            )
        }
    }

    private fun baseFailure(result: AlpineInstallResult): StepFailure? = when (result) {
        AlpineInstallResult.AlreadyReady, is AlpineInstallResult.BaseInstalled, is AlpineInstallResult.ToolsInstalled -> null
        AlpineInstallResult.BaseNotInstalled -> StepFailure("ENVIRONMENT_NOT_READY", "基础环境尚未安装")
        is AlpineInstallResult.UnsupportedAbi -> StepFailure("UNSUPPORTED_ABI", "当前设备架构 ${result.abi} 没有对应的根文件系统")
        AlpineInstallResult.RootUnavailable -> StepFailure("ROOT_REQUIRED", "当前后端需要 Root 授权才能安装基础环境")
        AlpineInstallResult.BusyBoxUnavailable -> StepFailure("BUSYBOX_MISSING", "缺少 BusyBox，无法完成解包")
        AlpineInstallResult.EnvironmentUnavailable -> StepFailure("ENVIRONMENT_UNAVAILABLE", "Linux 环境目录不可写")
        is AlpineInstallResult.Failed -> StepFailure(
            "INSTALL_FAILED",
            "安装在 ${result.stage.name.lowercase()} 阶段失败" +
                listOfNotNull(result.code, result.message).joinToString("：").let { detail ->
                    if (detail.isBlank()) "" else "（$detail）"
                },
            stage = result.stage.name.lowercase(),
        )
    }

    private fun baseFailure(result: DebianInstallResult): StepFailure? = when (result) {
        DebianInstallResult.AlreadyReady, is DebianInstallResult.BaseInstalled, is DebianInstallResult.ToolsInstalled -> null
        DebianInstallResult.BaseNotInstalled -> StepFailure("ENVIRONMENT_NOT_READY", "基础环境尚未安装")
        is DebianInstallResult.UnsupportedAbi -> StepFailure("UNSUPPORTED_ABI", "当前设备架构 ${result.abi} 没有对应的根文件系统")
        DebianInstallResult.RootUnavailable -> StepFailure("ROOT_REQUIRED", "当前后端需要 Root 授权才能安装基础环境")
        DebianInstallResult.BusyBoxUnavailable -> StepFailure("BUSYBOX_MISSING", "缺少 BusyBox，无法完成解包")
        DebianInstallResult.EnvironmentUnavailable -> StepFailure("ENVIRONMENT_UNAVAILABLE", "Linux 环境目录不可写")
        is DebianInstallResult.Failed -> StepFailure(
            "INSTALL_FAILED",
            "安装在 ${result.stage.name.lowercase()} 阶段失败" +
                listOfNotNull(result.code, result.message).joinToString("：").let { detail ->
                    if (detail.isBlank()) "" else "（$detail）"
                },
            stage = result.stage.name.lowercase(),
        )
    }

    private fun profileFailure(
        target: LinuxEnvironmentTarget,
        profile: LinuxPackageProfile,
        distribution: LinuxDistribution,
        result: PackageProfileInstallResult,
    ): StepFailure? = when (result) {
        PackageProfileInstallResult.AlreadyReady, PackageProfileInstallResult.Installed -> null
        PackageProfileInstallResult.EnvironmentNotReady -> StepFailure("ENVIRONMENT_NOT_READY", "基础环境或公共工具尚未就绪")
        PackageProfileInstallResult.UnsupportedDistribution ->
            StepFailure("UNSUPPORTED_DISTRIBUTION", unsupportedDistributionReason(profile, distribution))
        is PackageProfileInstallResult.DependencyMissing ->
            StepFailure("DEPENDENCY_MISSING", "组件 ${result.profileId} 尚未安装")
        is PackageProfileInstallResult.Failed -> {
            val detail = result.failure
            val code = when (detail?.cause) {
                "timeout" -> "INSTALL_TIMEOUT"
                "process_not_started" -> "PROCESS_NOT_STARTED"
                "command_exit" -> "COMMAND_FAILED"
                else -> "INSTALL_FAILED"
            }
            StepFailure(
                code,
                buildString {
                    append(target.wireName)
                    append(" 在 ")
                    append(detail?.step ?: result.stage.name.lowercase())
                    append(" 阶段失败")
                    detail?.let { failure ->
                        append("，原因 ")
                        append(failure.cause)
                        failure.exitCode?.let { append("，退出码 ").append(it) }
                        failure.reason?.let { append("，").append(it) }
                    }
                },
                stage = result.stage.name.lowercase(),
                detail = detail,
            )
        }
    }

    private fun apkFailure(result: ApkAnalysisInstallResult): StepFailure? = when (result) {
        ApkAnalysisInstallResult.AlreadyReady, ApkAnalysisInstallResult.Installed -> null
        ApkAnalysisInstallResult.EnvironmentNotReady -> StepFailure("ENVIRONMENT_NOT_READY", "基础环境或公共工具尚未就绪")
        is ApkAnalysisInstallResult.InsufficientSpace -> StepFailure(
            "INSUFFICIENT_SPACE",
            "空间不足：需要 ${result.requiredBytes} 字节，可用 ${result.availableBytes} 字节",
        )
        is ApkAnalysisInstallResult.Failed -> StepFailure(
            "INSTALL_FAILED",
            "在 ${result.stage.name.lowercase()} 阶段失败",
            stage = result.stage.name.lowercase(),
        )
    }

    private fun runtimeFailure(runtime: RuntimeVersion?, result: RuntimeInstallResult): StepFailure? = when (result) {
        RuntimeInstallResult.AlreadyInstalled, is RuntimeInstallResult.Installed -> null
        RuntimeInstallResult.EnvironmentNotReady -> StepFailure("ENVIRONMENT_NOT_READY", "基础环境或公共工具尚未就绪")
        is RuntimeInstallResult.InsufficientSpace -> StepFailure(
            "INSUFFICIENT_SPACE",
            "空间不足：需要 ${result.requiredBytes} 字节，可用 ${result.availableBytes} 字节",
        )
        is RuntimeInstallResult.Failed -> {
            val detail = result.detail
            val code = when {
                detail.cause == "download_or_verify_failed" -> "DOWNLOAD_FAILED"
                detail.step.startsWith("verify") -> "VERIFY_FAILED"
                detail.cause == "environment_not_ready" -> "ENVIRONMENT_NOT_READY"
                else -> "INSTALL_FAILED"
            }
            StepFailure(
                code,
                buildString {
                    append(runtime?.family ?: detail.family)
                    append(' ')
                    append(runtime?.version ?: detail.version)
                    append(" 在 ")
                    append(detail.step)
                    append(" 阶段失败，原因 ")
                    append(detail.cause)
                    detail.outputTail?.takeIf { it.isNotBlank() }?.let { tail ->
                        append("；输出 ")
                        append(tail.takeLast(200))
                    }
                },
                stage = detail.step,
            )
        }
    }
}

private class EnvironmentLayout(context: Context, distribution: LinuxDistribution) {
    val rootfs = LinuxEnvironmentPaths.rootfsDir(context, distribution)
    val backend: LinuxExecutionBackend = LinuxEnvironmentPaths.backendOf(rootfs.absolutePath)

    fun ready(target: LinuxEnvironmentTarget): Boolean = when (target) {
        LinuxEnvironmentTarget.BASE -> LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)
        LinuxEnvironmentTarget.COMMON_TOOLS -> AlpineEnvironmentPaths.commonToolsReady(rootfs.absolutePath)
        LinuxEnvironmentTarget.APK_ANALYSIS -> linuxApkAnalysisReady(rootfs)
        LinuxEnvironmentTarget.RUNTIME -> false
        else -> target.profile?.let { linuxPackageProfileReady(rootfs, it) } == true
    }
}

/** `linux_environment` 的执行入口；参数形状见 `AgentLinuxEnvironmentToolCatalog`。 */
internal class LinuxEnvironmentTool(private val context: Context) {
    fun execute(arguments: JSONObject): JSONObject = when (arguments.optString("action").trim().lowercase().ifBlank { "status" }) {
        "status" -> LinuxEnvironmentInstallHost.status(context, distribution())
        "install" -> {
            val target = LinuxEnvironmentTarget.parse(arguments.optString("target"))
            if (target == null) {
                LinuxEnvironmentInstallHost.failure(
                    "INVALID_PROFILE",
                    "target 需为 " + LinuxEnvironmentTarget.entries
                        .filter { it.publiclyInstallable }
                        .joinToString("、") { it.wireName },
                )
            } else {
                startJson(target, null)
            }
        }
        "install_runtime" -> {
            val runtime = RuntimeCatalog.version(
                arguments.optString("runtime").trim().lowercase(),
                arguments.optString("runtime_version").trim(),
            )
            if (runtime == null) {
                LinuxEnvironmentInstallHost.failure(
                    "INVALID_RUNTIME",
                    "runtime 与 runtime_version 需取自清单：" + RuntimeCatalog.families.joinToString("；") { family ->
                        "${family.id}（${family.versions.joinToString("/") { it.version }}）"
                    },
                )
            } else {
                startJson(LinuxEnvironmentTarget.RUNTIME, runtime)
            }
        }
        "switch_runtime" -> {
            val runtime = RuntimeCatalog.version(
                arguments.optString("runtime").trim().lowercase(),
                arguments.optString("runtime_version").trim(),
            )
            val installer = RuntimeInstaller(context, distribution())
            when {
                runtime == null -> LinuxEnvironmentInstallHost.failure(
                    "INVALID_RUNTIME",
                    "runtime 与 runtime_version 需取自清单：" + RuntimeCatalog.families.joinToString("；") { family ->
                        "${family.id}（${family.versions.joinToString("/") { it.version }}）"
                    },
                )
                !installer.isInstalled(runtime) -> LinuxEnvironmentInstallHost.failure(
                    "RUNTIME_NOT_INSTALLED",
                    "${runtime.family} ${runtime.version} 尚未安装；已装版本：" +
                        installer.installedVersions(runtime.family).joinToString(", ").ifBlank { "无" },
                )
                installer.activate(runtime) -> JSONObject()
                    .put("ok", true)
                    .put("tool", "linux_environment")
                    .put("action", "switch_runtime")
                    .put("runtime", runtime.family)
                    .put("runtime_version", runtime.version)
                else -> LinuxEnvironmentInstallHost.failure(
                    "SWITCH_FAILED",
                    "切换 ${runtime.family} ${runtime.version} 失败，命令链接未能重建",
                )
            }
        }
        "wait" -> LinuxEnvironmentInstallHost.waitFor(
            jobId = arguments.optString("job_id").trim().ifBlank { null },
            timeoutMs = arguments.optLong("timeout_ms", 30_000L),
        )
        else -> LinuxEnvironmentInstallHost.failure(
            "INVALID_ACTION",
            "action 需为 status、install、install_runtime 或 wait",
        )
    }

    private fun startJson(target: LinuxEnvironmentTarget, runtime: RuntimeVersion?): JSONObject =
        when (val start = LinuxEnvironmentInstallHost.start(context, distribution(), target, runtime)) {
            is LinuxEnvironmentStart.Started -> JSONObject()
                .put("ok", true)
                .put("tool", "linux_environment")
                .put("action", if (runtime == null) "install" else "install_runtime")
                .put("job", start.job.toJson())
            is LinuxEnvironmentStart.Busy -> LinuxEnvironmentInstallHost.failure(
                "INSTALL_BUSY",
                "已有安装任务在进行：${start.job.target.wireName}",
            ).put("job", start.job.toJson())
            is LinuxEnvironmentStart.Rejected -> LinuxEnvironmentInstallHost.failure(start.code, start.message)
        }

    private fun distribution(): LinuxDistribution = LinuxEnvironmentSettingsRepository.current(context)
}

/** 完整安装计划；UI 两档额外展开构建工具链与渲染预览。 */
internal fun installPlanFor(target: LinuxEnvironmentTarget): List<LinuxEnvironmentTarget> = when (target) {
    LinuxEnvironmentTarget.BASE -> listOf(LinuxEnvironmentTarget.BASE)
    LinuxEnvironmentTarget.COMMON_TOOLS -> listOf(LinuxEnvironmentTarget.BASE, LinuxEnvironmentTarget.COMMON_TOOLS)
    LinuxEnvironmentTarget.KIMI -> listOf(
        LinuxEnvironmentTarget.BASE,
        LinuxEnvironmentTarget.COMMON_TOOLS,
        LinuxEnvironmentTarget.NODE,
        LinuxEnvironmentTarget.KIMI,
    )
    LinuxEnvironmentTarget.WEB_UI -> listOf(
        LinuxEnvironmentTarget.BASE,
        LinuxEnvironmentTarget.COMMON_TOOLS,
        LinuxEnvironmentTarget.NODE,
        LinuxEnvironmentTarget.WEB_UI,
    )
    LinuxEnvironmentTarget.UI_GTK, LinuxEnvironmentTarget.UI_QT -> listOf(
        LinuxEnvironmentTarget.BASE,
        LinuxEnvironmentTarget.COMMON_TOOLS,
        LinuxEnvironmentTarget.TOOLCHAIN,
        LinuxEnvironmentTarget.UI_PREVIEW,
        target,
    )
    else -> listOf(LinuxEnvironmentTarget.BASE, LinuxEnvironmentTarget.COMMON_TOOLS, target)
}

/** 计划中第一个在当前发行版没有规格的包档；目标自身优先，报告用户请求的组件而不是它的依赖。 */
internal fun unsupportedProfileFor(
    target: LinuxEnvironmentTarget,
    distribution: LinuxDistribution,
): LinuxPackageProfile? =
    (listOf(target) + installPlanFor(target)).firstNotNullOfOrNull { step ->
        step.profile?.takeIf { !it.supports(distribution) }
    }

internal fun unsupportedDistributionReason(
    profile: LinuxPackageProfile,
    distribution: LinuxDistribution,
): String = if (profile.supportedDistributions.isEmpty()) {
    "组件 ${profile.id} 在当前发行版 ${distribution.wireName} 没有对应规格"
} else {
    "组件 ${profile.id} 仅支持 ${profile.supportedDistributions.joinToString("、") { it.wireName }} 环境，" +
        "当前发行版为 ${distribution.wireName}"
}
