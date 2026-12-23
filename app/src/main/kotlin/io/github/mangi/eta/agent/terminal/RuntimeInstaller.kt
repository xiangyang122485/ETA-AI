package io.github.mangi.eta.agent.terminal

import android.content.Context
import android.os.Process as AndroidProcess
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.mangi.eta.agent.terminal.linux.InstallerShellRunner
import io.github.mangi.eta.agent.terminal.linux.extractTermuxDebPackage
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifactDownloader

internal enum class RuntimeInstallStage {
    CHECKING,
    DOWNLOADING,
    EXTRACTING,
    VERIFYING,
    ACTIVATING,
    COMPLETE,
}

internal data class RuntimeInstallProgress(
    val stage: RuntimeInstallStage,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
)

internal sealed interface RuntimeInstallResult {
    data object AlreadyInstalled : RuntimeInstallResult
    data object EnvironmentNotReady : RuntimeInstallResult
    data class InsufficientSpace(val requiredBytes: Long, val availableBytes: Long) : RuntimeInstallResult
    data class Installed(val version: String) : RuntimeInstallResult
    data class Failed(val detail: RuntimeFailureDetail) : RuntimeInstallResult
}

/** 安装失败的唯一归因；与诊断日志同一行，界面与工具回执都读这里的字段。 */
internal data class RuntimeFailureDetail(
    val family: String,
    val version: String,
    val step: String,
    val cause: String,
    val outputTail: String? = null,
) {
    fun line(): String = buildString {
        append("Runtime action=install family=").append(family)
        append(" version=").append(version)
        append(" step=").append(step)
        append(" outcome=failed cause=").append(cause)
        append(" outputChars=").append(outputTail?.length ?: 0)
        // 自检失败只有「原文」能区分是命令没起来、还是命令自己报错，日志里必须留一份。
        outputTail?.takeIf(String::isNotBlank)?.let { tail ->
            append(" outputTail=").append(tail.replace('\n', ' ').replace('\r', ' '))
        }
    }
}

/**
 * 运行时安装器：下载 → 校验 → 解包到暂存目录 → 自检 → 原子改名 → 切换 current。
 *
 * 自检在 guest 里跑真实命令，任何一步不过都回滚暂存目录，不留半成品；
 * 版本目录只在自检通过后才出现，所以「已安装」始终等于「能跑」。
 */
internal class RuntimeInstaller private constructor(
    private val context: Context,
    private val rootfs: File,
    private val terminalEnvironment: TerminalEnvironment,
    private val requiresCommonTools: Boolean,
) {
    constructor(context: Context, distribution: LinuxDistribution) : this(
        context,
        LinuxEnvironmentPaths.rootfsDir(context, distribution),
        distribution.terminalEnvironment,
        true,
    )

    constructor(context: Context, rootfs: File) : this(context, rootfs, TerminalEnvironment.CUSTOM_LINUX, false)

    private val downloader = VerifiedArtifactDownloader()

    fun isInstalled(runtime: RuntimeVersion): Boolean {
        val dir = versionDir(runtime)
        return File(dir, META_FILE).isFile && commandPresent(dir, runtime.versionArgs.first())
    }

    fun isInstalled(familyId: String, version: String): Boolean =
        RuntimeCatalog.version(familyId, version)?.let(::isInstalled) == true

    fun verifiedAvailability(familyId: String): RuntimeVersion? {
        val version = currentVersion(familyId) ?: return null
        val runtime = RuntimeCatalog.version(familyId, version) ?: return null
        if (!isInstalled(runtime)) return null
        if (runtime.commands.any { !commandPresent(versionDir(runtime), it) }) return null
        return runtime
    }

    fun installedVersions(familyId: String): List<String> {
        val family = RuntimeCatalog.family(familyId) ?: return emptyList()
        return family.versions.map { it.version }.filter { version ->
            File(versionDir(familyId, version), META_FILE).isFile
        }
    }

    fun currentVersion(familyId: String): String? {
        val link = File(File(runtimeRoot(), familyId), "current")
        if (!Files.isSymbolicLink(link.toPath())) return null
        val target = runCatching { Files.readSymbolicLink(link.toPath()).toString() }.getOrNull() ?: return null
        val dir = if (File(target).isAbsolute) File(target) else File(link.parentFile, target)
        return dir.name.takeIf { dir.isDirectory }
    }

    suspend fun install(
        runtime: RuntimeVersion,
        onProgress: suspend (RuntimeInstallProgress) -> Unit = {},
    ): RuntimeInstallResult = withContext(Dispatchers.IO) {
        installMutex.withLock { installLocked(runtime, onProgress) }
    }

    private suspend fun installLocked(
        runtime: RuntimeVersion,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ): RuntimeInstallResult {
        AndroidAgentLogger.debug {
            "Runtime install begin family=${runtime.family} version=${runtime.version} " +
                "rootfs=${rootfs.absolutePath} backend=${LinuxEnvironmentPaths.backendOf(rootfs.absolutePath)} " +
                "downloadBytes=${runtime.downloadBytes} installBytes=${runtime.installBytes} " +
                "commands=${runtime.commands} args=${runtime.versionArgs} expect=${runtime.versionExpect}"
        }
        if (isInstalled(runtime)) {
            AndroidAgentLogger.debug {
                "Runtime install skip family=${runtime.family} version=${runtime.version} reason=already_installed " +
                    "current=${currentVersion(runtime.family)}"
            }
            if (currentVersion(runtime.family) == null) activateForBackend(runtime)
            return RuntimeInstallResult.AlreadyInstalled
        }
        onProgress(RuntimeInstallProgress(RuntimeInstallStage.CHECKING))
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath) ||
            requiresCommonTools && !File(rootfs, AlpineEnvironmentPaths.COMMON_TOOLS_MARKER).isFile
        ) {
            return failed(runtime, "precheck", "environment_not_ready")
        }
        missingRequiredCommand(runtime)?.let { command ->
            return failed(runtime, "precheck", "requires_$command")
        }
        val available = rootfs.usableSpace
        AndroidAgentLogger.debug {
            "Runtime install precheck family=${runtime.family} version=${runtime.version} " +
                "available=$available required=${runtime.installBytes + DISK_MARGIN_BYTES}"
        }
        if (available > 0 && available < runtime.installBytes + DISK_MARGIN_BYTES) {
            return RuntimeInstallResult.InsufficientSpace(
                requiredBytes = runtime.installBytes + DISK_MARGIN_BYTES,
                availableBytes = available,
            )
        }

        if (!claimMarketDirectories()) {
            return failed(runtime, "prepare", "environment_not_writable")
        }
        AndroidAgentLogger.debug {
            "Runtime install dirs claimed family=${runtime.family} version=${runtime.version} " +
                "market=${runtimeRoot().absolutePath} uid=${AndroidProcess.myUid()}"
        }

        val staging = File(File(runtimeRoot(), runtime.family), ".${runtime.version}.installing")
        val totalBytes = runtime.downloadBytes
        try {
            if (!removeTree(staging)) {
                return failed(runtime, "staging", "staging_cleanup_failed")
            }
            require(staging.mkdirs() || staging.isDirectory)

            var completedBytes = 0L
            for (part in runtime.artifacts) {
                val artifact = part.artifact
                val archive = File(downloadDirectory(), artifact.fileName)
                AndroidAgentLogger.debug {
                    "Runtime download family=${runtime.family} version=${runtime.version} " +
                        "artifact=${artifact.id} file=${artifact.fileName} size=${artifact.sizeBytes} " +
                        "sha256=${artifact.sha256} payload=${part.payload::class.simpleName} " +
                        "url=${artifact.url} preferred=${artifact.preferredUrls} fallback=${artifact.fallbackUrls}"
                }
                val verified = downloader.download(artifact, archive) { downloaded, _ ->
                    onProgress(
                        RuntimeInstallProgress(
                            RuntimeInstallStage.DOWNLOADING,
                            completedBytes + downloaded.coerceAtMost(artifact.sizeBytes),
                            totalBytes,
                        ),
                    )
                }
                if (!verified) {
                    return failed(runtime, "download:${artifact.id}", "download_or_verify_failed")
                }
                AndroidAgentLogger.debug {
                    "Runtime download done family=${runtime.family} version=${runtime.version} " +
                        "artifact=${artifact.id} bytes=${archive.length()}"
                }
                onProgress(
                    RuntimeInstallProgress(
                        RuntimeInstallStage.EXTRACTING,
                        completedBytes + artifact.sizeBytes,
                        totalBytes,
                    ),
                )
                extractPayload(part, archive, staging)
                val handedOver = handStagingToApp(staging)
                AndroidAgentLogger.debug {
                    "Runtime extract family=${runtime.family} version=${runtime.version} " +
                        "artifact=${artifact.id} handover=$handedOver entries=${staging.list()?.size ?: -1}"
                }
                if (!handedOver) {
                    return failed(runtime, "extract", "ownership_handover_failed")
                }
                archive.delete()
                completedBytes += artifact.sizeBytes
            }

            runtime.wrappers.forEach { (name, script) ->
                val wrapper = File(staging, "bin/$name")
                wrapper.parentFile?.mkdirs()
                wrapper.writeText(script)
                if (!wrapper.setExecutable(true, false)) {
                    return failed(runtime, "extract", "wrapper_not_executable")
                }
            }

            onProgress(RuntimeInstallProgress(RuntimeInstallStage.VERIFYING, totalBytes, totalBytes))
            File(staging, META_FILE).writeText(meta(runtime))
            val binaryName = runtime.versionArgs.first()
            var appSeesBinary = commandPresent(staging, binaryName)
            // 运行命令的是 guest；App 身份 stat 不了（例如软链在 App 视角解析失败）时以 guest 为准。
            var guestSeesBinary = appSeesBinary || guestHasBinary(staging, binaryName)
            AndroidAgentLogger.debug {
                "Runtime verify staging family=${runtime.family} version=${runtime.version} " +
                    "bin=$binaryName appSees=$appSeesBinary guestSees=$guestSeesBinary " +
                    "binListing=${File(staging, "bin").list()?.joinToString(",") ?: "absent"}"
            }
            if (!appSeesBinary && promoteSingleSubdirectory(staging, binaryName)) {
                AndroidAgentLogger.warn(
                    "Runtime action=install family=${runtime.family} version=${runtime.version} " +
                        "step=extract outcome=flattened reason=nested_archive_root",
                )
                appSeesBinary = commandPresent(staging, binaryName)
                guestSeesBinary = appSeesBinary || guestHasBinary(staging, binaryName)
            }
            if (!appSeesBinary && !guestSeesBinary) {
                return failed(runtime, "verify", "missing_binary", outputTail = describeStaging(staging, binaryName))
            }
            checkInGuest(runtime, staging)?.let { output ->
                return failed(runtime, "verify", "self_check_failed", outputTail = output)
            }

            val target = versionDir(runtime)
            target.parentFile?.mkdirs()
            if (!removeTree(target)) {
                return failed(runtime, "activate", "version_cleanup_failed")
            }
            if (!staging.renameTo(target)) {
                return failed(runtime, "activate", "rename_failed")
            }
            AndroidAgentLogger.debug {
                "Runtime activate rename family=${runtime.family} version=${runtime.version} " +
                    "target=${target.absolutePath} exists=${target.isDirectory}"
            }
            onProgress(RuntimeInstallProgress(RuntimeInstallStage.ACTIVATING, totalBytes, totalBytes))
            val chrootBackend = LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) == LinuxExecutionBackend.CHROOT
            // 失败回滚要把 current 还给装之前那一版，否则旧版本也会跟着失联。
            val previousCurrent = currentVersion(runtime.family)
            AndroidAgentLogger.debug {
                "Runtime activate begin family=${runtime.family} version=${runtime.version} " +
                    "backend=$chrootBackend previousCurrent=$previousCurrent"
            }
            val activateFailure = if (chrootBackend) {
                activateViaRoot(runtime)
            } else {
                activateDetail(runtime)
            }
            if (activateFailure != null) {
                rollbackActivation(runtime, previousCurrent)
                return failed(runtime, "activate", "link_failed", outputTail = activateFailure)
            }
            checkInGuest(runtime, null)?.let { output ->
                // 真实命令输出放最后：界面只留回执尾部 160 字，诊断信息排在它前面。
                val detail = if (chrootBackend) "${describeActivation(runtime)} $output" else output
                rollbackActivation(runtime, previousCurrent)
                return failed(runtime, "verify", "command_link_failed", outputTail = detail)
            }
            onProgress(RuntimeInstallProgress(RuntimeInstallStage.COMPLETE, totalBytes, totalBytes))
            AndroidAgentLogger.info(
                "Runtime action=install family=${runtime.family} version=${runtime.version} " +
                    "outcome=succeeded bytes=$totalBytes",
            )
            changes.update { it + 1 }
            return RuntimeInstallResult.Installed(runtime.version)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            AndroidAgentLogger.warn(
                "Runtime action=install family=${runtime.family} version=${runtime.version} " +
                    "step=extract outcome=failed type=${throwable.javaClass.simpleName}",
            )
            return failed(runtime, "extract", "extract_failed", outputTail = throwable.message)
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    /** 切换当前版本；只改 current 链接与 /usr/local/bin 下的命令链接。 */
    fun activate(runtime: RuntimeVersion): Boolean =
        // chroot 下切换要 root 身份，但工具回执这一层不是 suspend；这里在 IO 线程上短路等待。
        if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) == LinuxExecutionBackend.CHROOT) {
            runBlocking(Dispatchers.IO) { activateViaRoot(runtime) == null }
        } else {
            activateDetail(runtime) == null
        }

    /**
     * 切换并留下可读的失败原因：失败时返回 `步骤: 原因`，界面回执与日志共用同一份文本，
     * 只报一个 link_failed 时没法判断是 current 链接、命令链接还是 profile 脚本出错。
     */
    internal fun activateDetail(runtime: RuntimeVersion): String? {
        var step = "version"
        val failure = runCatching {
            require(versionDir(runtime).isDirectory) { "version_dir_missing" }
            step = "current"
            switchCurrent(File(runtimeRoot(), runtime.family), runtime.version)
            step = "commands"
            linkCommands(runtime)
            step = "profile"
            writeEnvironmentScript()
        }.exceptionOrNull()
        if (failure == null) {
            AndroidAgentLogger.info(
                "Runtime action=switch family=${runtime.family} version=${runtime.version} outcome=succeeded",
            )
            changes.update { it + 1 }
            return null
        }
        val detail = "$step: " + (failure.message ?: failure.javaClass.simpleName)
        AndroidAgentLogger.warn(
            "Runtime action=activate family=${runtime.family} version=${runtime.version} " +
                "outcome=failed detail=$detail",
        )
        return detail
    }

    /**
     * chroot 的 rootfs 归 root，tar 解出来的目录属主与权限不受 App 控制，App 身份 stat/建链接会被拒；
     * 因此切换整套操作都交给 root，命令是否存在也在 shell 里用 `[ -e ]` 判断，不依赖 App 视角。
     * 成功返回 null，失败返回带 exitCode 与输出尾巴的原因。
     */
    private suspend fun activateViaRoot(runtime: RuntimeVersion): String? {
        val family = RuntimeCatalog.family(runtime.family) ?: return "family_missing"
        val prefix = versionDir(runtime)
        val familyDir = File(runtimeRoot(), runtime.family)
        val localBin = File(rootfs, "usr/local/bin")
        val displaced = File(runtimeRoot(), ".displaced/${runtime.family}")
        val profile = File(rootfs, "etc/profile.d/eta-runtimes.sh")
        val uid = AndroidProcess.myUid()
        val commands = family.versions.flatMap { it.commands }.distinct()
        val script = buildString {
            append("set -e\n")
            append("mkdir -p ").append(shellQuote(localBin.absolutePath)).append(' ')
            append(shellQuote(displaced.absolutePath)).append(' ')
            append(shellQuote(profile.parentFile?.absolutePath.orEmpty())).append('\n')
            // 先删再建：`rm -f` 对符号链接只删链接本身，不会像 `mv` 那样把它挪进 current 指向的旧版本目录。
            // 之前用 `.current.tmp` + `mv` 时，装第二个版本后 current 仍指向旧版本，自检版本号对不上。
            append("rm -f ").append(shellQuote(File(familyDir, "current").absolutePath)).append('\n')
            append("ln -s ").append(shellQuote(runtime.version)).append(' ')
            append(shellQuote(File(familyDir, "current").absolutePath)).append('\n')
            // 清掉历史版本目录里被 mv 误放的临时链接。
            append("rm -f ").append(shellQuote(familyDir.absolutePath)).append("/*/.current.tmp\n")
            commands.forEach { command ->
                val target = shellQuote(File(prefix, "bin/$command").absolutePath)
                val link = File(localBin, command).absolutePath
                append("if [ -e $target ] || [ -L $target ]; then\n")
                // 别人的同名命令（含符号链接）先整条搬走，卸载时由 restoreDisplaced 还原；我们自己的链接直接替换。
                append("eta_own=0\n")
                append("if [ -L ").append(shellQuote(link)).append(" ]; then\n")
                append("case \"${'$'}(readlink ").append(shellQuote(link)).append(")\" in\n")
                append("*/opt/eta/runtimes/").append(runtime.family).append("/*) eta_own=1 ;;\n")
                append("esac\nfi\n")
                append("if [ \"${'$'}eta_own\" -eq 0 ] && { [ -e ").append(shellQuote(link))
                append(" ] || [ -L ").append(shellQuote(link)).append(" ]; }; then\n")
                append("mv -f ").append(shellQuote(link)).append(' ')
                append(shellQuote(File(displaced, command).absolutePath)).append("\nfi\n")
                append("rm -f ").append(shellQuote(link)).append('\n')
                append("ln -s ")
                append(shellQuote("../../../opt/eta/runtimes/${runtime.family}/current/bin/$command"))
                append(' ').append(shellQuote(link)).append("\nfi\n")
            }
            // 自检要跑的这条命令必须有链接，否则 guest 会落到系统同名的旧版本上。
            val primary = File(localBin, runtime.versionArgs.first()).absolutePath
            append("if [ ! -L ").append(shellQuote(primary)).append(" ] && [ ! -e ")
            append(shellQuote(primary)).append(" ]; then\n")
            append("printf 'missing_link %s\\n' ").append(shellQuote(runtime.versionArgs.first())).append("\n")
            append("exit 9\nfi\n")
            append("cat > ").append(shellQuote(profile.absolutePath)).append(" <<'ETA_PROFILE_EOF'\n")
            append(ENVIRONMENT_SCRIPT)
            append("ETA_PROFILE_EOF\n")
            append("chown ").append(uid).append(':').append(uid).append(' ')
            append(shellQuote(profile.absolutePath)).append('\n')
        }
        AndroidAgentLogger.debug {
            "Runtime activate script family=${runtime.family} version=${runtime.version} " +
                "script=${script.replace('\n', ';')}"
        }
        val result = InstallerShellRunner.run(script, DIRECTORY_CLAIM_TIMEOUT_SECONDS, TerminalEnvironment.ANDROID)
        if (result.exitCode != 0) {
            AndroidAgentLogger.warn(
                "Runtime action=activate_via_root family=${runtime.family} version=${runtime.version} " +
                    "outcome=failed exitCode=${result.exitCode} " +
                    "output=${result.output.takeLast(OUTPUT_TAIL_CHARS)}",
            )
            return "root_activate_failed exitCode=${result.exitCode} " + result.output.takeLast(OUTPUT_TAIL_CHARS)
        }
        AndroidAgentLogger.debug {
            "Runtime action=activate_via_root family=${runtime.family} version=${runtime.version} " +
                "outcome=succeeded output=${result.output.takeLast(OUTPUT_TAIL_CHARS)}"
        }
        changes.update { it + 1 }
        return null
    }

    /**
     * 命令链接自检失败时带回判定所需的最少信息：链接指向、current、直连版本目录命令的输出。
     * 格式刻意压短，因为界面只保留回执尾部 160 字，真实自检输出要留在最后。
     */
    private suspend fun describeActivation(runtime: RuntimeVersion): String {
        val command = runtime.versionArgs.first()
        val link = File(rootfs, "usr/local/bin/$command").absolutePath
        val current = File(runtimeRoot(), "${runtime.family}/current").absolutePath
        val target = File(versionDir(runtime), "bin/$command").absolutePath
        val script = buildString {
            append("printf 'link=%s cur=%s direct=%s' ")
            append("\"${'$'}(readlink ").append(shellQuote(link)).append(" 2>&1)\" ")
            append("\"${'$'}(readlink ").append(shellQuote(current)).append(" 2>&1)\" ")
            append("\"${'$'}(").append(shellQuote(target)).append(" ").append(runtime.versionArgs.drop(1).joinToString(" ") { shellQuote(it) })
            append(" 2>&1 | tail -n 1)\"\n")
        }
        return runCatching {
            InstallerShellRunner.run(script, PRECHECK_TIMEOUT_SECONDS, TerminalEnvironment.ANDROID).output
        }.getOrNull().orEmpty().replace('\n', ' ').take(STATUS_CHARS)
    }

    /**
     * 安装在切换或切换后自检失败：删掉新版本目录，把 current 还给装之前那一版；
     * 没有可回退的版本时才清链接并还原被替换的同名命令。
     */
    private suspend fun rollbackActivation(runtime: RuntimeVersion, previousVersion: String?) {
        removeTree(versionDir(runtime))
        val previous = previousVersion
            ?.takeIf { it != runtime.version }
            ?.let { RuntimeCatalog.version(runtime.family, it) }
            ?.takeIf { isInstalled(it) }
        AndroidAgentLogger.warn(
            "Runtime rollback family=${runtime.family} version=${runtime.version} " +
                "removed=${!versionDir(runtime).exists()} previous=$previousVersion restore=${previous?.version}",
        )
        if (previous != null && activateViaRoot(previous) == null) return
        removeCommandLinks(runtime.family)
        restoreDisplaced(runtime.family)
    }

    /** 版本目录里是否有这条命令；软链本身也算有——解析软链的是 guest，不是 App。 */
    private fun commandPresent(prefix: File, command: String): Boolean {
        val path = File(prefix, "bin/$command").toPath()
        return Files.exists(path) || Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    }

    fun activate(familyId: String, version: String): Boolean =
        RuntimeCatalog.version(familyId, version)?.let(::activate) == true

    /** chroot 的 rootfs 归 root，切换交给 root；PRoot 里 rootfs 归 App，照常用 App 身份。 */
    private suspend fun activateForBackend(runtime: RuntimeVersion): Boolean =
        if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) == LinuxExecutionBackend.CHROOT) {
            activateViaRoot(runtime) == null
        } else {
            activate(runtime)
        }

    /**
     * 卸载一个版本。若卸的正是当前版本，就把 current 交给清单里剩下最新的一个；
     * 一个不剩时清掉 current 与本市场自己建的命令链接，别人的链接不动。
     */
    suspend fun uninstall(runtime: RuntimeVersion): Boolean {
        if (!versionDir(runtime).exists()) {
            AndroidAgentLogger.warn(
                "Runtime action=uninstall family=${runtime.family} version=${runtime.version} " +
                    "outcome=failed cause=not_installed",
            )
            return false
        }
        if (!deleteVersionDir(runtime)) {
            AndroidAgentLogger.warn(
                "Runtime action=uninstall family=${runtime.family} version=${runtime.version} " +
                    "outcome=failed cause=delete_failed",
            )
            return false
        }
        val family = RuntimeCatalog.family(runtime.family)
        if (family == null) {
            changes.update { it + 1 }
            return true
        }
        val remaining = family.versions.filter { isInstalled(it) }
        if (remaining.isEmpty()) {
            Files.deleteIfExists(File(File(runtimeRoot(), runtime.family), "current").toPath())
            removeCommandLinks(runtime.family)
            restoreDisplaced(runtime.family)
        } else if (currentVersion(runtime.family) == null) {
            activateForBackend(remaining.first())
        }
        writeEnvironmentScript()
        AndroidAgentLogger.info(
            "Runtime action=uninstall family=${runtime.family} version=${runtime.version} " +
                "outcome=succeeded remaining=${remaining.size}",
        )
        changes.update { it + 1 }
        return true
    }

    private fun deleteVersionDir(runtime: RuntimeVersion): Boolean =
        !versionDir(runtime).exists() || versionDir(runtime).deleteRecursively()

    private fun switchCurrent(familyDir: File, version: String) {
        require(familyDir.mkdirs() || familyDir.isDirectory)
        val link = File(familyDir, "current")
        val temp = File(familyDir, ".current.tmp")
        Files.deleteIfExists(temp.toPath())
        Files.createSymbolicLink(temp.toPath(), Paths.get(version))
        Files.move(temp.toPath(), link.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun linkCommands(runtime: RuntimeVersion) {
        val family = RuntimeCatalog.family(runtime.family) ?: return
        val localBin = File(rootfs, "usr/local/bin").apply { mkdirs() }
        val prefix = versionDir(runtime)
        family.versions.flatMap { it.commands }.distinct().forEach { command ->
            val link = File(localBin, command)
            if (!commandPresent(prefix, command)) {
                if (isOurLink(link, runtime.family)) Files.deleteIfExists(link.toPath())
                return@forEach
            }
            if (Files.isSymbolicLink(link.toPath())) {
                // 旧档留下的同名命令也是符号链接：直接删会让卸载后无从还原，必须一并备份。
                if (isOurLink(link, runtime.family)) {
                    Files.deleteIfExists(link.toPath())
                } else {
                    displace(link, runtime.family, command)
                }
            } else if (link.exists()) {
                displace(link, runtime.family, command)
            }
            Files.createSymbolicLink(
                link.toPath(),
                Paths.get("../../../opt/eta/runtimes/${runtime.family}/current/bin/$command"),
            )
        }
    }

    private fun removeCommandLinks(familyId: String) {
        val family = RuntimeCatalog.family(familyId) ?: return
        val localBin = File(rootfs, "usr/local/bin")
        family.versions.flatMap { it.commands }.distinct().forEach { command ->
            val link = File(localBin, command)
            if (isOurLink(link, familyId)) Files.deleteIfExists(link.toPath())
        }
    }

    /** 只认解析后落在本市场目录里的链接，避免误删 uv、包管理器或用户自己放的同名命令。 */
    private fun isOurLink(link: File, familyId: String): Boolean {
        if (!Files.isSymbolicLink(link.toPath())) return false
        val raw = runCatching { Files.readSymbolicLink(link.toPath()) }.getOrNull() ?: return false
        val resolved = if (raw.isAbsolute) raw else (link.parentFile?.toPath() ?: return false).resolve(raw)
        return resolved.normalize().startsWith(File(runtimeRoot(), familyId).toPath())
    }

    private fun displace(link: File, familyId: String, command: String) {
        val backup = File(File(runtimeRoot(), ".displaced/$familyId"), command)
        backup.parentFile?.mkdirs()
        Files.deleteIfExists(backup.toPath())
        Files.move(link.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /**
     * 卸载最后一个版本或安装回滚后，把当初替换掉的旧命令搬回 /usr/local/bin。
     * 只在目标位置空着时搬；用户后来又放了同名命令时保留备份、绝不覆盖。
     */
    private fun restoreDisplaced(familyId: String) {
        val dir = File(runtimeRoot(), ".displaced/$familyId")
        if (!dir.isDirectory) return
        val localBin = File(rootfs, "usr/local/bin")
        var restored = 0
        var skipped = 0
        dir.listFiles()?.sortedBy { it.name }?.forEach { backup ->
            if (restoreDisplacedEntry(backup, File(localBin, backup.name))) restored++ else skipped++
        }
        if (dir.list().isNullOrEmpty()) dir.deleteRecursively()
        AndroidAgentLogger.info(
            "Runtime action=restore_links family=$familyId restored=$restored skipped=$skipped",
        )
    }

    private fun writeEnvironmentScript() {
        val dir = File(rootfs, "etc/profile.d")
        if (!dir.isDirectory && !dir.mkdirs()) return
        File(dir, "eta-runtimes.sh").writeText(ENVIRONMENT_SCRIPT)
    }

    /**
     * 解包走 guest 原生 tar：arm64 原生解码比 Java 堆内 XZ 快得多，也不受字典内存上限约束
     * （rustc 组件的 128 MiB 字典曾把 Java 路径直接抛 MemoryLimitException）。
     * 制品已按清单 sha256 校验，归档内容可信；归档先移进 rootfs/tmp，guest 内才读得到。
     */
    private suspend fun extractInGuest(archive: File, staging: File, stripComponents: Int) {
        val guestArchive = File(rootfs, "tmp/eta-runtime-" + archive.name)
        try {
            Files.move(archive.toPath(), guestArchive.toPath(), StandardCopyOption.REPLACE_EXISTING)
            val script = guestTarExtractScript(guestPath(guestArchive), guestPath(staging), stripComponents)
            AndroidAgentLogger.debug {
                "Runtime extract begin archive=${archive.name} staging=${staging.absolutePath} " +
                    "strip=$stripComponents script=$script"
            }
            val result = InstallerShellRunner.run(
                command = script,
                timeoutSeconds = EXTRACT_TIMEOUT_SECONDS,
                environment = terminalEnvironment,
                linuxRootfsPath = rootfs.absolutePath,
            )
            AndroidAgentLogger.debug {
                "Runtime extract result archive=${archive.name} exitCode=${result.exitCode} " +
                    "outputTail=${result.output.takeLast(OUTPUT_TAIL_CHARS)}"
            }
            if (result.exitCode != 0) {
                throw IOException("guest tar exitCode=${result.exitCode} " + result.output.takeLast(OUTPUT_TAIL_CHARS))
            }
        } finally {
            guestArchive.delete()
        }
    }

    /**
     * Termux deb 与平台 zip 里是单个文件，Java 侧按成员名取；体积都在几十 MB 内，
     * 不值得为它们再起一次 guest tar。tar 归档仍走 guest 原生解包。
     */
    private suspend fun extractPayload(part: RuntimeArtifact, archive: File, staging: File) {
        when (val payload = part.payload) {
            is RuntimePayload.Tar -> extractInGuest(archive, staging, payload.stripComponents)
            is RuntimePayload.DebJar -> {
                val target = File(staging, "lib/${payload.fileName}")
                if (!extractTermuxDebMember(archive, payload.memberSuffix, target, MAX_DEB_MEMBER_BYTES)) {
                    throw IOException("deb member not found: ${payload.memberSuffix}")
                }
            }
            RuntimePayload.TermuxAapt2 -> {
                val libraryDir = File(staging, "lib").apply { mkdirs() }
                val target = File(staging, "libexec/aapt2")
                if (!extractTermuxDebPackage(archive, libraryDir, target, longArrayOf(MAX_AAPT2_EXTRACTED_BYTES))) {
                    throw IOException("deb aapt2 payload not found")
                }
                if (!target.setExecutable(true, false)) {
                    throw IOException("aapt2 not executable")
                }
            }
            is RuntimePayload.ZipMember -> {
                val target = File(staging, payload.relativePath)
                if (!extractZipMember(archive, payload.entryName, target, MAX_ZIP_MEMBER_BYTES)) {
                    throw IOException("zip member not found: ${payload.entryName}")
                }
            }
            is RuntimePayload.ZipTree -> {
                val files = extractZipTree(
                    archive = archive,
                    targetDir = staging,
                    stripComponents = payload.stripComponents,
                    executablePrefixes = payload.executablePrefixes,
                    maxTotalBytes = MAX_ZIP_TREE_BYTES,
                )
                if (files == 0) throw IOException("zip tree is empty: ${archive.name}")
            }
        }
    }

    /** 装前检查 guest PATH；缺命令时返回空串以外的命令名，由调用方在下载前失败。 */
    private suspend fun missingRequiredCommand(runtime: RuntimeVersion): String? {
        if (runtime.requiredCommands.isEmpty()) return null
        val script = buildString {
            append("for eta_required in ")
            append(runtime.requiredCommands.joinToString(" ") { shellQuote(it) })
            append("; do command -v \"${'$'}eta_required\" >/dev/null 2>&1 || ")
            append("{ printf '%s' \"${'$'}eta_required\"; exit 4; }; done\n")
        }
        val result = runCatching {
            InstallerShellRunner.run(
                command = script,
                timeoutSeconds = PRECHECK_TIMEOUT_SECONDS,
                environment = terminalEnvironment,
                linuxRootfsPath = rootfs.absolutePath,
            )
        }.getOrNull() ?: return runtime.requiredCommands.first()
        if (result.exitCode == 0) return null
        return result.output.trim().takeIf { it in runtime.requiredCommands }
            ?: runtime.requiredCommands.first()
    }

    /**
     * 自检命令在 guest 里执行。给暂存版本目录时验证刚解出的 `<目录>/bin`；
     * 不给时走 /usr/local/bin，验证的是切换后的命令链接。
     */
    private suspend fun checkInGuest(runtime: RuntimeVersion, stagingDir: File?): String? {
        val bin = stagingDir?.let { guestPath(File(it, "bin")) } ?: "/usr/local/bin"
        val probe = runtime.buildProbe
        val script = if (probe == null) {
            runtimeSelfCheckScript(bin, runtime.versionArgs, runtime.versionExpect)
        } else {
            val root = stagingDir?.let(::guestPath) ?: "/opt/eta/runtimes/${runtime.family}/current"
            runtimeBuildProbeScript(bin, root, probe.body)
        }
        val result = runCatching {
            InstallerShellRunner.run(
                command = script,
                timeoutSeconds = probe?.timeoutSeconds ?: VERIFY_TIMEOUT_SECONDS,
                environment = terminalEnvironment,
                linuxRootfsPath = rootfs.absolutePath,
            )
        }.getOrNull() ?: run {
            AndroidAgentLogger.warn(
                "Runtime self-check family=${runtime.family} bin=$bin outcome=not_started",
            )
            return "self-check process not started"
        }
        AndroidAgentLogger.debug {
            "Runtime self-check family=${runtime.family} bin=$bin exitCode=${result.exitCode} " +
                "script=${script.replace('\n', ';')} output=${result.output.takeLast(OUTPUT_TAIL_CHARS)}"
        }
        if (result.exitCode == 0) return null
        return listOfNotNull("exitCode=${result.exitCode}", result.output.takeLast(OUTPUT_TAIL_CHARS))
            .joinToString(" ")
    }

    /**
     * 归档自带的顶层目录没被剥掉时，内容会整体落在唯一的一层子目录下；
     * 把这一层提上来一次，避免因为剥层数与归档实际结构不一致而白下一遍几十 MB。
     */
    private fun promoteSingleSubdirectory(staging: File, binaryName: String): Boolean {
        val subdirs = staging.listFiles()?.filter { it.isDirectory } ?: return false
        if (subdirs.size != 1) return false
        val nested = subdirs.single()
        if (!commandPresent(nested, binaryName)) return false
        nested.listFiles()?.forEach { child -> child.renameTo(File(staging, child.name)) }
        nested.delete()
        return commandPresent(staging, binaryName)
    }

    /** guest 是真正执行运行时的地方；App 侧 stat 失败不代表 guest 里不可用。 */
    private suspend fun guestHasBinary(staging: File, binaryName: String): Boolean = runCatching {
        InstallerShellRunner.run(
            command = "test -e " + shellQuote(guestPath(File(staging, "bin/$binaryName"))) + "\n",
            timeoutSeconds = PRECHECK_TIMEOUT_SECONDS,
            environment = terminalEnvironment,
            linuxRootfsPath = rootfs.absolutePath,
        ).exitCode == 0
    }.getOrDefault(false)

    /**
     * 缺版本命令时，把该文件在 App 与 guest 两侧的真实状态带进回执：
     * 是根本没解出来、还是软链指到了不存在的目标、还是磁盘满了。
     */
    private suspend fun describeStaging(staging: File, binaryName: String): String {
        val binary = File(staging, "bin/$binaryName")
        val javaState = when {
            binary.exists() -> "ok"
            Files.isSymbolicLink(binary.toPath()) -> "link->" + runCatching {
                Files.readSymbolicLink(binary.toPath()).toString()
            }.getOrNull().orEmpty() + ":dangling"
            else -> "absent"
        }
        val binEntries = runCatching { File(staging, "bin").list()?.size ?: -1 }.getOrDefault(-1)
        val guest = runCatching {
            InstallerShellRunner.run(
                command = "stat -c '%F %N' " + shellQuote(guestPath(binary)) + " 2>&1; df -k " +
                    shellQuote(guestPath(staging)) + " 2>&1 | tail -n 1\n",
                timeoutSeconds = PRECHECK_TIMEOUT_SECONDS,
                environment = terminalEnvironment,
                linuxRootfsPath = rootfs.absolutePath,
            ).output
        }.getOrNull().orEmpty().replace('\n', ' ')
        return "bin=$binEntries java=$javaState guest=$guest"
    }

    private fun failed(
        runtime: RuntimeVersion,
        step: String,
        cause: String,
        outputTail: String? = null,
    ): RuntimeInstallResult.Failed {
        val detail = RuntimeFailureDetail(
            family = runtime.family,
            version = runtime.version,
            step = step,
            cause = cause,
            outputTail = outputTail,
        )
        AndroidAgentLogger.info(detail.line())
        return RuntimeInstallResult.Failed(detail)
    }

    /**
     * chroot 的 rootfs 由 root 解包，/opt、/usr/local、/etc 都是 root:root 0755，
     * App 进程在里面建不了任何东西；先把市场要写的目录交还给 App，Java 侧的
     * mkdir/write/rename 才走得通。PRoot 的 rootfs 本来归 App，直接跳过。
     */
    private suspend fun claimMarketDirectories(): Boolean {
        if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) != LinuxExecutionBackend.CHROOT) return true
        val uid = AndroidProcess.myUid()
        val paths = listOf(
            File(rootfs, "opt/eta/runtimes"),
            File(rootfs, "usr/local/bin"),
            File(rootfs, "etc/profile.d"),
        ).joinToString(" ") { shellQuote(it.absolutePath) }
        val command = "mkdir -p $paths || exit 66\nchown $uid:$uid $paths || exit 67\n"
        val result = InstallerShellRunner.run(command, DIRECTORY_CLAIM_TIMEOUT_SECONDS, TerminalEnvironment.ANDROID)
        if (result.exitCode != 0) {
            AndroidAgentLogger.warn(
                "Runtime action=claim outcome=failed exitCode=${result.exitCode} " +
                    "outputTail=${result.output.takeLast(OUTPUT_TAIL_CHARS)}",
            )
        }
        return result.exitCode == 0
    }

    /**
     * 上次失败或旧版本留下的目录可能是 root 解包出来的，App 身份删不掉；
     * chroot 先让 root 扫一遍，再退回自己删。PRoot 直接自己删。
     */
    private suspend fun removeTree(target: File): Boolean {
        if (!target.exists()) return true
        if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) == LinuxExecutionBackend.CHROOT) {
            val result = InstallerShellRunner.run(
                "rm -rf " + shellQuote(target.absolutePath) + "\n",
                DIRECTORY_CLAIM_TIMEOUT_SECONDS,
                TerminalEnvironment.ANDROID,
            )
            if (result.exitCode == 0 && !target.exists()) return true
        }
        return target.deleteRecursively()
    }

    /**
     * tar 在 guest 里以 root 解包，包内目录仍归 root；隐式目录还可能带着紧权限，
     * 交还 App 后要能进目录、stat 软链，写 wrapper、改名与卸载才做得到。
     */
    private suspend fun handStagingToApp(staging: File): Boolean {
        if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) != LinuxExecutionBackend.CHROOT) return true
        val uid = AndroidProcess.myUid()
        val command = "chown -R $uid:$uid " + shellQuote(staging.absolutePath) + " || exit 67\n" +
            "chmod -R a+rX " + shellQuote(staging.absolutePath) + " || exit 68\n"
        val result = InstallerShellRunner.run(command, DIRECTORY_CLAIM_TIMEOUT_SECONDS, TerminalEnvironment.ANDROID)
        AndroidAgentLogger.debug {
            "Runtime handover staging=${staging.absolutePath} uid=$uid exitCode=${result.exitCode} " +
                "output=${result.output.takeLast(OUTPUT_TAIL_CHARS)}"
        }
        if (result.exitCode != 0) {
            AndroidAgentLogger.warn(
                "Runtime action=handover outcome=failed exitCode=${result.exitCode} " +
                    "outputTail=${result.output.takeLast(OUTPUT_TAIL_CHARS)}",
            )
        }
        return result.exitCode == 0
    }

    private fun meta(runtime: RuntimeVersion): String = buildString {
        append("family=").append(runtime.family).append('\n')
        append("version=").append(runtime.version).append('\n')
        runtime.artifacts.forEach { part ->
            append("artifact=").append(part.artifact.id).append(' ').append(part.artifact.sha256).append('\n')
        }
        append("installed_at=").append(System.currentTimeMillis()).append('\n')
    }

    private fun guestPath(file: File): String = "/" + file.relativeTo(rootfs).invariantSeparatorsPath

    private fun runtimeRoot(): File = File(rootfs, "opt/eta/runtimes")

    private fun downloadDirectory(): File = File(context.cacheDir, "linux-installer/runtimes")

    private fun versionDir(runtime: RuntimeVersion): File = versionDir(runtime.family, runtime.version)

    private fun versionDir(familyId: String, version: String): File =
        File(File(runtimeRoot(), familyId), version)

    companion object {
        /** 装/卸/切换成功的进程级信号；栈内页面不重组合，市场列表靠它重扫。 */
        val changes = MutableStateFlow(0L)

        private const val META_FILE = ".eta-runtime"
        private const val VERIFY_TIMEOUT_SECONDS = 120L
        private const val EXTRACT_TIMEOUT_SECONDS = 600L
        private const val DIRECTORY_CLAIM_TIMEOUT_SECONDS = 120L
        private const val PRECHECK_TIMEOUT_SECONDS = 30L
        private const val OUTPUT_TAIL_CHARS = 400
        /** 诊断行本身的长度上限；界面只显示回执尾部 160 字，别把真实输出挤出去。 */
        private const val STATUS_CHARS = 96
        private const val DISK_MARGIN_BYTES = 256L * 1024 * 1024
        private const val MAX_DEB_MEMBER_BYTES = 32L * 1024L * 1024L
        private const val MAX_AAPT2_EXTRACTED_BYTES = 64L * 1024L * 1024L
        private const val MAX_ZIP_MEMBER_BYTES = 64L * 1024L * 1024L
        private const val MAX_ZIP_TREE_BYTES = 512L * 1024L * 1024L
        private val installMutex = Mutex()

        /**
         * 每装/卸一次重写；内容只判断 current 是否存在，不写死版本号，
         * 所以切换版本不需要再改这里。非登录 Shell 拿不到 profile.d，命令链接本身不依赖这些变量。
         */
        private val ENVIRONMENT_SCRIPT = """
            # Generated by Eta runtime marketplace. Do not edit.
            if [ -x /opt/eta/runtimes/jdk/current/bin/java ]; then
              JAVA_HOME=/opt/eta/runtimes/jdk/current
              export JAVA_HOME
            fi
            if [ -x /opt/eta/runtimes/go/current/bin/go ]; then
              GOROOT=/opt/eta/runtimes/go/current
              export GOROOT
            fi
        """.trimIndent() + "\n"
    }
}

/**
 * 把被替换的旧命令搬回原位；目标已被占用（含断链符号链接）时不覆盖，备份留着下次再说。
 * 搬的是条目本身，所以旧符号链接的类型与指向原样保留。
 */
internal fun restoreDisplacedEntry(backup: File, target: File): Boolean {
    if (target.exists() || Files.isSymbolicLink(target.toPath())) return false
    return runCatching {
        target.parentFile?.mkdirs()
        Files.move(backup.toPath(), target.toPath())
        true
    }.getOrDefault(false)
}

/** 已装运行时的快照，给界面与模型侧的状态查询共用。 */
internal fun runtimeInstalledSnapshot(context: Context, distribution: LinuxDistribution): Map<String, List<String>> {
    val installer = RuntimeInstaller(context, distribution)
    return RuntimeCatalog.families.associate { family -> family.id to installer.installedVersions(family.id) }
}

/**
 * 自检脚本：binDir 必须是命令所在目录（暂存时是 `<staging>/bin`，切换后是 `/usr/local/bin`）。
 * 少一层 bin 时 shell 只会回一句 not found，日志里看不出是路径拼错。
 */
internal fun runtimeSelfCheckScript(binDir: String, versionArgs: List<String>, versionExpect: String): String =
    buildString {
        val command = versionArgs.first()
        val args = versionArgs.drop(1).joinToString(" ") { shellQuote(it) }
        append("set -e\n")
        append("eta_out=$(").append(shellQuote("$binDir/$command")).append(' ').append(args).append(" 2>&1) || ")
        append("{ printf '%s\n' \"\$eta_out\"; exit 3; }\n")
        append("printf '%s\n' \"\$eta_out\" | grep -F -q ").append(shellQuote(versionExpect))
        // 命令跑通但版本对不上时，把真实输出带回去，否则回执只剩一个 exitCode=1。
        append(" || { printf '%s\n' \"\$eta_out\"; exit 1; }\n")
    }

/**
 * guest 原生解包脚本：GNU tar 自动识别 gzip/xz；--no-same-owner 跳过逐文件 chown，
 * 权限位仍按归档恢复（可执行位不能丢）。stripComponents 来自钉死的清单，不是用户输入。
 */
internal fun guestTarExtractScript(archiveGuestPath: String, stagingGuestPath: String, stripComponents: Int): String =
    "set -e\ntar --no-same-owner -xf " + shellQuote(archiveGuestPath) +
        " -C " + shellQuote(stagingGuestPath) + " --strip-components=" + stripComponents + "\n"

/**
 * 构建链自检：先固定 `$eta_bin` 与 `$eta_root` 再执行脚本体，
 * 暂存自检与切换后自检只差这两个路径，脚本体本身完全一致。
 */
internal fun runtimeBuildProbeScript(binDir: String, rootDir: String, body: String): String =
    buildString {
        append("set -e\n")
        append("eta_bin=").append(shellQuote(binDir)).append('\n')
        append("eta_root=").append(shellQuote(rootDir)).append('\n')
        append(body.trimStart())
    }
