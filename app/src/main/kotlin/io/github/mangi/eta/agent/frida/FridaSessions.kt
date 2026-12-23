package io.github.mangi.eta.agent.frida

import android.content.Context
import android.os.Build
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.device.PrivilegedShell
import io.github.mangi.eta.agent.terminal.ProgrammaticCommandResult
import io.github.mangi.eta.agent.terminal.RootShellTerminalController
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.core.AgentLogger
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject

/** 动态注入流程里的失败一律带码，调用方把码原样交给模型，便于它决定换参数还是先补环境。 */
internal class FridaException(val code: String, message: String) : Exception(message)

/**
 * 注入会话编排：把一个真实 APK 重打包成带 gadget 的同名克隆，安装、启动、经回环控制通道跑脚本。
 *
 * 分工：
 * - 解包/回编译/签名在设备的 Linux 环境里做（apktool、apksigner、JDK），工作目录放在 `/workspace/frida`，
 *   Android 侧与 guest 侧看到的是同一份物理文件；
 * - 取源 APK、安装、启动、清理走特权通道（`pm install`/`am start` 需要 shell 或 root 权限；有 root 用 root，否则 adb），二进制分块 `dd` 传输；
 * - APK 内的新增条目与对齐由 [FridaApkZip] 在本进程里完成，不依赖设备上的 zipalign。
 *
 * 原应用完全不动：克隆包名是 `<原包名>.eta.frida.<后缀>`，单独安装、单独卸载。
 */
internal class FridaSessions(
    private val context: Context,
    private val terminal: RootShellTerminalController,
    private val logger: AgentLogger,
) : AutoCloseable {

    companion object {
        const val PROFILE_APK_ANALYSIS = "apk_analysis"
        const val COMPONENT_JDK = "jdk"
        const val DEVICE_ABI = "arm64-v8a"

        /** 脚本的方法面；只读工具只能碰前一组。 */
        val READ_ONLY_METHODS = setOf("info", "listClasses", "listMembers", "readStatic", "hookCounts")
        val ALL_METHODS = READ_ONLY_METHODS + setOf("writeStatic", "callStatic", "hook", "unhookAll", "eval")

        private const val CHUNK = 1 shl 20
        private const val REMOTE_DIR = "/data/local/tmp/eta-frida"
        private const val ADB_TIMEOUT_SECONDS = 120L
        private const val GUEST_TIMEOUT_SECONDS = 900L
        private const val HELLO_TIMEOUT_MS = 90_000L
        private const val STATE_PREPARED = "prepared"
        private const val STATE_RUNNING = "running"
        private const val STATE_STOPPED = "stopped"
        private const val JOB = "job.json"
        private const val JOB_VERSION = 1
        private const val MAX_SOURCE_BYTES = 400L * 1024 * 1024
        private val ABI_ENTRY = Regex("lib/([^/]+)/.+")
    }

    private val execution = terminal.executionContext
    private val hostWorkspace = File(execution.linuxHostWorkspacePath)
    private val guestWorkspace = execution.linuxWorkspacePath.trimEnd('/')
    private val rootHost = File(hostWorkspace, "frida")
    private val servers = ConcurrentHashMap<String, FridaControlServer>()
    private val lock = Any()
    private val random = SecureRandom()

    /**
     * 能力盘点。只读：不绑端口、不解包，也不改任何状态；JDK 一项在 Linux 环境里实际探一次命令解析。
     *
     * `ready` 是 prepare 的硬前提，缺哪一项由 `blocking` 点名，模型据此先去补环境。
     */
    fun status(): JSONObject {
        val profiles = execution.linuxInstalledProfiles
        val sessions = listSessions()
        val blocking = buildList {
            if (!PrivilegedShell.available) add("root 或 adb")
            if (!execution.linuxReady) add("linux")
            if (PROFILE_APK_ANALYSIS !in profiles) add(PROFILE_APK_ANALYSIS)
            // JDK 没有独立的安装档：apk_analysis 档安装时用发行版包管理器带进来，只能探不能用档名判。
            if (execution.linuxReady && !jdkReady()) add(COMPONENT_JDK)
            if (DEVICE_ABI !in Build.SUPPORTED_ABIS) add("abi")
        }
        return JSONObject()
            .put("ok", true)
            .put("ready", blocking.isEmpty())
            .put("blocking", JSONArray(blocking))
            .put(
                "adb",
                JSONObject()
                    .put("enabled", AdbAccess.isEnabled)
                    .put("detail", AdbAccess.state.value.detail),
            )
            .put("privileged_identity", PrivilegedShell.identity)
            .put(
                "linux",
                JSONObject()
                    .put("ready", execution.linuxReady)
                    .put("backend", execution.linuxBackend.wireName)
                    .put("environment", execution.linuxEnvironment.wireName)
                    .put("profiles", JSONArray(profiles)),
            )
            .put("device_abi", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("injection_abi", DEVICE_ABI)
            .put("methods", JSONArray(ALL_METHODS.toList().sorted()))
            .put("read_only_methods", JSONArray(READ_ONLY_METHODS.toList().sorted()))
            .put("sessions", sessions)
    }

    /** 会话列表；只读。 */
    fun listSessions(): JSONArray {
        val out = JSONArray()
        val dirs = rootHost.listFiles()?.filter { it.isDirectory } ?: return out
        for (dir in dirs.sortedByDescending { it.lastModified() }) {
            val job = readJob(dir) ?: continue
            out.put(summaryOf(job))
        }
        return out
    }

    /**
     * 重打包：取源 APK → guest 解包 → 改清单 → 回编译 → 补 gadget/脚本/引导 dex → 对齐 → 签名。
     *
     * 中间产物（源包、解包目录、未签名包）在成功后删除，只留可反复安装的签名包与 job.json。
     * 失败时整个会话目录清掉，不把半成品留在设备上。
     */
    fun prepare(packageName: String, apkPath: String?, suffix: String): JSONObject = synchronized(lock) {
        val packageArg = packageName.trim()
        val sourceArg = apkPath?.trim().orEmpty()
        if (packageArg.isEmpty() && sourceArg.isEmpty()) {
            throw FridaException("INVALID_ARGUMENT", "需要 package 或 apk_path 之一")
        }
        checkPrepareReady()
        val id = newSessionId()
        val dir = File(rootHost, id)
        if (!dir.mkdirs()) throw FridaException("SESSION_CREATE_FAILED", "无法创建会话目录 ${dir.absolutePath}")
        val token = randomHex(16)
        val server = startServer(id, port = 0, token = token)
        try {
            val source = File(dir, "source.apk")
            val sourceLabel = fetchSource(packageArg, sourceArg, source)
            val abis = listAbis(source)
            validateAbis(abis)
            val sourceDexCount = FridaApkZip.dexCount(source)

            val decoded = File(dir, "decoded")
            guestOrFail("解包 APK", "apktool d -f -s -o ${q(guestOf(decoded))} ${q(guestOf(source))}")
            val resourcesPackage = normalizeResourcesInfo(decoded)
            val manifestFile = File(decoded, "AndroidManifest.xml")
            if (!manifestFile.isFile) throw FridaException("DECODE_FAILED", "解包结果缺少 AndroidManifest.xml")
            val manifestText = manifestFile.readText()
            val originalPackage = FridaManifest.packageOf(manifestText)
                ?: throw FridaException("MANIFEST_INVALID", "源 APK 的 AndroidManifest.xml 缺少 package 属性")
            if (packageArg.isNotEmpty() && packageArg != originalPackage) {
                throw FridaException(
                    "PACKAGE_MISMATCH",
                    "APK 的实际包名是 $originalPackage，与参数 package=$packageArg 不一致",
                )
            }
            val targetPackage = FridaManifest.clonePackage(originalPackage, suffix)
            val rewritten = try {
                FridaManifest.rewrite(manifestText, targetPackage)
            } catch (invalid: FridaManifest.ManifestException) {
                throw FridaException(invalid.code, invalid.message ?: "清单改写失败")
            }
            manifestFile.writeText(rewritten.text)

            val unsigned = File(dir, "unsigned.apk")
            guestOrFail("回编译 APK", "apktool b -f -o ${q(guestOf(unsigned))} ${q(guestOf(decoded))}")
            if (!unsigned.isFile) throw FridaException("REBUILD_FAILED", "apktool 没有产出回编译 APK")

            val gadgetDir = File(dir, "gadget")
            FridaAssets.copyTo(context, FridaAssets.GADGET, File(gadgetDir, "libgadget.so"))
            File(gadgetDir, "libgadget.config.so").writeText(gadgetConfig())
            File(gadgetDir, "libgadgetscript.so").writeBytes(scriptWithConfig(server.boundPort, token))
            val bootstrap = FridaAssets.read(context, FridaAssets.BOOTSTRAP)

            val dexEntries = FridaApkZip.dexCount(unsigned)
            val dexName = if (dexEntries == 0) "classes.dex" else "classes${dexEntries + 1}.dex"
            val injected = File(dir, "injected.apk")
            val report = try {
                FridaApkZip.rewrite(
                    source = unsigned,
                    target = injected,
                    additions = listOf(
                        FridaApkZip.BytesAddition(dexName, stored = true, data = bootstrap),
                        FridaApkZip.FileAddition("lib/$DEVICE_ABI/libgadget.so", stored = true, file = File(gadgetDir, "libgadget.so")),
                        FridaApkZip.FileAddition("lib/$DEVICE_ABI/libgadget.config.so", stored = true, file = File(gadgetDir, "libgadget.config.so")),
                        FridaApkZip.FileAddition("lib/$DEVICE_ABI/libgadgetscript.so", stored = true, file = File(gadgetDir, "libgadgetscript.so")),
                    ),
                )
            } catch (failure: IOException) {
                throw FridaException("REPACK_FAILED", "写入注入条目失败：${failure.message ?: failure.javaClass.simpleName}")
            }

            val signed = File(dir, "final.apk")
            sign(injected, signed)

            source.delete()
            decoded.deleteRecursively()
            unsigned.delete()
            injected.delete()
            gadgetDir.deleteRecursively()

            val job = JSONObject()
                .put("version", JOB_VERSION)
                .put("id", id)
                .put("package", originalPackage)
                .put("target_package", targetPackage)
                .put("suffix", suffix)
                .put("state", STATE_PREPARED)
                .put("port", server.boundPort)
                .put("token", token)
                .put("created_at", System.currentTimeMillis())
                .put("updated_at", System.currentTimeMillis())
                .put("source", sourceLabel)
                .put("abis", JSONArray(abis))
                .put("source_dex", sourceDexCount)
                .put("bootstrap_dex", dexName)
                .put("provider_authority", rewritten.providerAuthority)
                .put("expanded_names", rewritten.expandedNames)
                .put("resources_package", resourcesPackage ?: "")
                .put("apk", signed.name)
                .put("apk_size", signed.length())
                .put("apk_sha256", sha256Of(signed))
                .put("remote_apk", "$REMOTE_DIR/$id.apk")
                .put("entries_kept", report.keptEntries)
                .put("entries_stored_converted", report.storedConverted)
            writeJob(dir, job)
            logger.info("Agent frida action=prepare outcome=ready id=$id target=$targetPackage size=${signed.length()}")
            summaryOf(job)
                .put("signing", "APK 已用本机自签名密钥签名；克隆包与原应用可同时安装")
        } catch (failure: Throwable) {
            servers.remove(id)?.close()
            dir.deleteRecursively()
            throw failure
        }
    }

    /**
     * 安装并启动克隆，等脚本连上控制通道后返回进程信息。
     *
     * 应用之前留下的安装可直接复用（`pm install -r`）；`display_id` 非空时用 `am start --display` 起在指定屏。
     */
    fun start(sessionId: String, displayId: Int?): JSONObject = synchronized(lock) {
        val dir = sessionDir(sessionId)
        val job = readJob(dir) ?: throw FridaException("SESSION_NOT_FOUND", "找不到会话 $sessionId")
        if (!PrivilegedShell.available) throw FridaException("ADB_REQUIRED", "安装与启动注入包需要 root 或 adb 执行身份")
        val target = job.optString("target_package")
        if (target.isBlank()) throw FridaException("SESSION_INCOMPLETE", "会话 $sessionId 没有目标包名，请重新 prepare")
        val apk = File(dir, job.optString("apk", "final.apk"))
        if (!apk.isFile) throw FridaException("APK_MISSING", "会话 $sessionId 的注入包已不存在，请重新 prepare")
        val server = serverFor(job)
        val remote = job.optString("remote_apk").ifBlank { "$REMOTE_DIR/$sessionId.apk" }

        adbOrFail("准备设备临时目录", "mkdir -p $REMOTE_DIR && chmod 0777 $REMOTE_DIR && rm -f ${q(remote)}")
        pushRemote(apk, remote)
        // root 写出的文件属主是 root、默认 0600；放开读权限，root 被收回时 adb 仍能接着用这份包。
        adb("chmod 0644 ${q(remote)}")
        val remoteSize = remoteSize(remote)
        if (remoteSize != apk.length()) {
            adbOrFail("清理传输失败的安装包", "rm -f ${q(remote)}")
            throw FridaException("APK_TRANSFER_FAILED", "注入包传输不完整：本地 ${apk.length()} 字节，设备 ${remoteSize} 字节")
        }
        val install = adb("pm install -r ${q(remote)}", timeoutSeconds = 300)
        if (!install.succeeded || "Success" !in install.stdout.decodeToString()) {
            throw FridaException("INSTALL_FAILED", "安装注入包失败：${detail(install)}")
        }
        val installedPath = adb("pm path ${q(target)}")
        if (!installedPath.succeeded || installedPath.stdout.isEmpty()) {
            throw FridaException("INSTALL_FAILED", "安装返回成功但 pm path 查不到 $target")
        }
        val launcher = resolveLauncher(target)
        // 已在运行的进程不会再实例化 Provider，gadget 也就不会重新加载；先停掉，保证每次 start 都是一次完整注入。
        adb("am force-stop ${q(target)}", timeoutSeconds = 60)
        val command = buildString {
            append("am start -n ").append(shellQuote(launcher))
            if (displayId != null && displayId != 0) append(" --display ").append(displayId)
        }
        adbOrFail("启动注入包", command, timeoutSeconds = 120)
        val pid = server.awaitPeer(HELLO_TIMEOUT_MS)
            ?: throw FridaException(
                "CHANNEL_TIMEOUT",
                "注入进程在 ${HELLO_TIMEOUT_MS / 1000} 秒内没有连接控制通道：应用可能启动即退出或脚本未加载。" +
                    "最近日志：${recentFridaLog()}",
            )
        val info = try {
            server.request(pid, "info", JSONObject(), 20_000)
        } catch (failure: FridaChannelException) {
            throw FridaException(failure.code, "控制通道握手后读取进程信息失败：${failure.message}")
        }
        val runningPackage = info.optString("packageName")
        if (runningPackage != target) {
            throw FridaException("CHANNEL_MISMATCH", "控制通道连上的进程包名是 $runningPackage，预期 $target")
        }
        job.put("state", STATE_RUNNING)
            .put("pid", pid)
            .put("display_id", displayId ?: 0)
            .put("launcher", launcher)
            .put("updated_at", System.currentTimeMillis())
        writeJob(dir, job)
        logger.info("Agent frida action=start outcome=connected id=$sessionId pid=$pid target=$target")
        summaryOf(job)
            .put("info", info)
            .put("note", "会话保持在线；宿主进程重启后脚本会重新连接同一端口，下一条 call 会自动等回连")
    }

    /**
     * 经控制通道调用脚本方法。
     *
     * [allowMutations] 由工具面决定：只读工具在此处硬拦写方法与任意代码执行，不依赖提示词约束。
     */
    fun call(
        sessionId: String,
        method: String,
        params: JSONObject,
        allowMutations: Boolean,
        timeoutMs: Long,
    ): JSONObject {
        if (method.isBlank()) throw FridaException("INVALID_ARGUMENT", "需要 method")
        if (method !in ALL_METHODS) throw FridaException("UNKNOWN_METHOD", "不支持的方法：$method")
        if (!allowMutations && method !in READ_ONLY_METHODS) {
            throw FridaException("READ_ONLY_VIOLATION", "$method 会改动目标进程，只读工具不允许调用，请改用 frida_instrument")
        }
        val job = readJob(sessionDir(sessionId)) ?: throw FridaException("SESSION_NOT_FOUND", "找不到会话 $sessionId")
        if (job.optString("state") != STATE_RUNNING) {
            throw FridaException("SESSION_NOT_RUNNING", "会话 $sessionId 尚未启动，请先 start")
        }
        val server = serverFor(job)
        val recordedPid = job.optInt("pid", -1)
        val pid = recordedPid.takeIf { it > 0 && server.isConnected(it) }
            ?: server.awaitPeer(5_000)
            ?: throw FridaException("NOT_CONNECTED", "注入进程不在线：应用可能已被停止或冻结，请重新 start")
        val result = try {
            server.request(pid, method, params, timeoutMs.coerceIn(1_000, 120_000))
        } catch (failure: FridaChannelException) {
            throw FridaException(failure.code, failure.message ?: "控制通道调用失败")
        }
        return JSONObject()
            .put("ok", true)
            .put("id", sessionId)
            .put("pid", pid)
            .put("method", method)
            .put("result", result)
    }

    /**
     * 停止会话：强制停止克隆进程、按需卸载、清理设备临时包。
     *
     * `keep_installed=true` 时保留安装（下次 start 省去重装），只停进程与端口。
     */
    fun stop(sessionId: String, keepInstalled: Boolean): JSONObject = synchronized(lock) {
        val dir = sessionDir(sessionId)
        val job = readJob(dir) ?: throw FridaException("SESSION_NOT_FOUND", "找不到会话 $sessionId")
        val target = job.optString("target_package")
        val notes = JSONArray()
        if (target.isNotBlank()) {
            val forceStop = adb("am force-stop ${q(target)}", timeoutSeconds = 60)
            if (!forceStop.succeeded) notes.put("强制停止返回异常：${detail(forceStop)}")
            if (!keepInstalled) {
                val uninstall = adb("pm uninstall ${q(target)}", timeoutSeconds = 120)
                if (!uninstall.succeeded || "Success" !in uninstall.stdout.decodeToString()) {
                    notes.put("卸载 $target 未成功：${detail(uninstall)}")
                }
            }
        }
        val remote = job.optString("remote_apk")
        if (remote.isNotBlank()) adb("rm -f ${q(remote)}", timeoutSeconds = 30)
        servers.remove(sessionId)?.close()
        job.put("state", if (keepInstalled) STATE_PREPARED else STATE_STOPPED)
            .put("pid", 0)
            .put("updated_at", System.currentTimeMillis())
        writeJob(dir, job)
        logger.info("Agent frida action=stop outcome=done id=$sessionId keep_installed=$keepInstalled")
        summaryOf(job).put("notes", notes)
    }

    /** 删除会话：先按不保留安装清理设备侧，再删本地目录；设备侧清理失败也照样删记录，并把原因带回。 */
    fun delete(sessionId: String): JSONObject {
        val notes = JSONArray()
        val summary = try {
            stop(sessionId, keepInstalled = false)
        } catch (failure: FridaException) {
            notes.put("停止会话未完成：${failure.message}")
            JSONObject().put("id", sessionId)
        }
        sessionDir(sessionId).deleteRecursively()
        return summary.put("deleted", true).put("notes", notes)
    }

    /** 只关本地监听，不动设备上的克隆应用；运行中的会话留给下一条消息继续用。 */
    override fun close() {
        servers.values.forEach { it.close() }
        servers.clear()
    }

    // ---- 环境与设备侧 ----

    private fun checkPrepareReady() {
        if (!PrivilegedShell.available) {
            throw FridaException("ADB_REQUIRED", "重打包流程需要 root 或 adb 执行身份：源包读取、安装与启动都走特权通道")
        }
        if (!execution.linuxReady) {
            throw FridaException("LINUX_ENVIRONMENT_NOT_READY", "Linux 工具环境尚未就绪，请先在设置中完成环境配置")
        }
        val profiles = execution.linuxInstalledProfiles
        if (PROFILE_APK_ANALYSIS !in profiles) {
            throw FridaException(
                "APK_ANALYSIS_NOT_READY",
                "Linux 环境缺少 APK 分析工具档（apktool/aapt2/apksigner）：先用 linux_environment 安装 target=$PROFILE_APK_ANALYSIS",
            )
        }
        if (!jdkReady()) {
            throw FridaException(
                "JDK_RUNTIME_NOT_READY",
                "Linux 环境里找不到 java/javac/keytool：JDK 随 apk_analysis 档一并安装，先在 linux_environment 重装 target=$PROFILE_APK_ANALYSIS，或在终端中安装 OpenJDK 后重试",
            )
        }
        if (DEVICE_ABI !in Build.SUPPORTED_ABIS) {
            throw FridaException("UNSUPPORTED_ABI", "本机不支持 $DEVICE_ABI，随包注入的 gadget 无法加载")
        }
    }

    /**
     * JDK 不是可安装的软件档：apk_analysis 档在安装时用发行版包管理器装到 `/usr/lib/jvm`，
     * RuntimeCatalog 则把它放到 `/opt/eta/runtimes/jdk/current`。两条落点都进 guest 的 PATH，
     * 所以只认环境里真正解析得到的命令，不按目录猜。
     */
    private fun jdkReady(): Boolean {
        if (!execution.linuxReady) return false
        return guest(
            "command -v java >/dev/null && command -v javac >/dev/null && command -v keytool >/dev/null",
            timeoutSeconds = 60,
        ).succeeded
    }

    /** 取源 APK：参数优先，其次按包名向系统要路径。返回给模型看的来源说明。 */
    private fun fetchSource(packageName: String, sourceArg: String, target: File): String {
        if (sourceArg.startsWith("$guestWorkspace/")) {
            // 参数由模型给，`../` 能把它带出工作区；落盘前按规范化后的真实路径再判一次。
            val root = hostWorkspace.canonicalFile
            val host = File(root, sourceArg.removePrefix("$guestWorkspace/")).canonicalFile
            if (!host.path.startsWith(root.path + File.separator)) {
                throw FridaException("INVALID_ARGUMENT", "源文件必须位于 Linux 工作区 $guestWorkspace 内：$sourceArg")
            }
            if (!host.isFile) throw FridaException("SOURCE_APK_MISSING", "工作区里没有文件 $sourceArg")
            copyLocal(host, target)
            return "工作区文件 $sourceArg"
        }
        val remote = if (sourceArg.isNotEmpty()) {
            val exists = adb("test -f ${q(sourceArg)} && echo yes || echo no")
            if (exists.stdout.decodeToString().trim() != "yes") {
                throw FridaException("SOURCE_APK_MISSING", "adb 身份读不到文件 $sourceArg（需在 /data/local/tmp 或 /sdcard 下）")
            }
            sourceArg
        } else {
            val path = resolvePackagePath(packageName)
            path
        }
        pullRemote(remote, target)
        return if (sourceArg.isNotEmpty()) "指定 APK $remote" else "$packageName 的 ${remote.removePrefix("package:")}"
    }

    private fun resolvePackagePath(packageName: String): String {
        val result = adbOrFail("查询应用安装路径", "pm path ${q(packageName)}")
        val path = result.stdout.decodeToString().lineSequence()
            .map { it.trim().removePrefix("package:") }
            .firstOrNull { it.endsWith(".apk") }
            ?: throw FridaException("SOURCE_APK_MISSING", "系统里找不到包 $packageName 的 APK")
        return path
    }

    private fun listAbis(apk: File): List<String> = try {
        ZipFile(apk).use { zip ->
            zip.entries().asSequence()
                .mapNotNull { ABI_ENTRY.matchEntire(it.name)?.groupValues?.get(1) }
                .distinct()
                .sorted()
                .toList()
        }
    } catch (failure: IOException) {
        throw FridaException("SOURCE_APK_INVALID", "源 APK 不是有效的 zip：${failure.message ?: failure.javaClass.simpleName}")
    }

    /**
     * 32 位包不能注入：gadget 只有 arm64 一份，纯 32 位应用在 arm64 设备上会按 32 位启动，
     * 加载不到 lib/arm64-v8a 里的 gadget，引导类会直接抛 UnsatisfiedLinkError。
     */
    private fun validateAbis(abis: List<String>) {
        if (abis.isEmpty()) return
        if (DEVICE_ABI !in abis) {
            throw FridaException(
                "INCOMPATIBLE_ABI",
                "源 APK 的本地库只包含 ${abis.joinToString()}，没有 $DEVICE_ABI，随包注入的 gadget 无法加载",
            )
        }
    }

    private fun pullRemote(remote: String, target: File) {
        val size = remoteSize(remote)
        if (size <= 0) throw FridaException("SOURCE_APK_EMPTY", "源 APK 大小为 $size 字节，无法重打包")
        if (size > MAX_SOURCE_BYTES) {
            throw FridaException("SOURCE_APK_TOO_LARGE", "源 APK 有 ${size} 字节，超过 ${MAX_SOURCE_BYTES} 字节上限")
        }
        FileOutputStream(target).use { output ->
            var index = 0
            var written = 0L
            while (written < size) {
                val chunk = minOf(CHUNK.toLong(), size - written)
                val result = adb(
                    "dd if=${q(remote)} bs=$CHUNK skip=$index count=1 2>/dev/null",
                    maxOutputBytes = chunk.toInt() + 64 * 1024,
                )
                if (!result.succeeded) {
                    throw FridaException("SOURCE_APK_TRANSFER", "读取源 APK 第 $index 块失败：${detail(result)}")
                }
                if (result.stdout.size.toLong() != chunk) {
                    throw FridaException(
                        "SOURCE_APK_TRANSFER",
                        "源 APK 第 $index 块长度不符：预期 $chunk 字节，实际 ${result.stdout.size} 字节",
                    )
                }
                output.write(result.stdout)
                written += chunk
                index++
            }
        }
    }

    private fun pushRemote(apk: File, remote: String) {
        FileInputStream(apk).use { input ->
            var index = 0
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                val data = if (read == buffer.size) buffer.copyOf() else buffer.copyOf(read)
                adbOrFail(
                    "传输注入包第 $index 块",
                    "dd of=${q(remote)} bs=$CHUNK seek=$index conv=notrunc 2>/dev/null",
                    timeoutSeconds = ADB_TIMEOUT_SECONDS,
                    stdin = data,
                )
                index++
            }
        }
    }

    private fun remoteSize(path: String): Long {
        val stat = adb("stat -c %s ${q(path)}")
        if (stat.succeeded) stat.stdout.decodeToString().trim().toLongOrNull()?.let { return it }
        val wc = adb("wc -c < ${q(path)}")
        return wc.stdout.decodeToString().trim().toLongOrNull()
            ?: throw FridaException("REMOTE_FILE_INVALID", "查不到设备上 ${path} 的大小：${detail(stat)}")
    }

    private fun resolveLauncher(targetPackage: String): String {
        val result = adbOrFail("解析启动组件", "cmd package resolve-activity --brief ${q(targetPackage)}", 60)
        val launcher = result.stdout.decodeToString().lineSequence()
            .map { it.trim() }
            .lastOrNull { it.startsWith("$targetPackage/") }
            ?: throw FridaException("NO_LAUNCHER_ACTIVITY", "注入包 $targetPackage 没有可启动的 Activity")
        return launcher
    }

    // ---- 签名 ----

    private fun sign(unsigned: File, signed: File) {
        val key = ensureSigningKey()
        guestOrFail(
            "签名 APK",
            "apksigner sign --ks ${q(guestOf(key.first))} --ks-pass ${shellQuote("pass:${key.second}")} " +
                "--key-pass ${shellQuote("pass:${key.second}")} " +
                "--in ${q(guestOf(unsigned))} --out ${q(guestOf(signed))}",
            timeoutSeconds = 600,
        )
        if (!signed.isFile) throw FridaException("SIGNING_FAILED", "apksigner 没有产出签名包")
        guestOrFail("校验签名", "apksigner verify ${q(guestOf(signed))}", timeoutSeconds = 300)
    }

    private fun ensureSigningKey(): Pair<File, String> {
        val dir = File(rootHost, "signing")
        val keyFile = File(dir, "eta-frida.jks")
        val passwordFile = File(dir, "password.txt")
        if (keyFile.isFile && passwordFile.isFile) {
            val password = passwordFile.readText().trim()
            if (password.isNotEmpty()) return keyFile to password
        }
        dir.mkdirs()
        val password = randomHex(16)
        guestOrFail(
            "生成本机签名密钥",
            "keytool -genkeypair -keystore ${q(guestOf(keyFile))} -storepass ${shellQuote(password)} " +
                "-keypass ${shellQuote(password)} -alias eta-frida -keyalg RSA -keysize 2048 " +
                "-validity 10000 -dname ${shellQuote("CN=Eta Frida")} -noprompt",
            timeoutSeconds = 120,
        )
        if (!keyFile.isFile) throw FridaException("SIGNING_KEY_FAILED", "keytool 没有生成密钥库")
        passwordFile.writeText(password)
        passwordFile.setReadable(false, false)
        passwordFile.setReadable(true, true)
        return keyFile to password
    }

    // ---- 控制通道 ----

    private fun startServer(id: String, port: Int, token: String): FridaControlServer {
        val server = FridaControlServer(port, token)
        try {
            server.start()
        } catch (failure: IOException) {
            throw FridaException("PORT_UNAVAILABLE", "控制通道无法在端口 $port 监听：${failure.message ?: failure.javaClass.simpleName}")
        }
        servers.put(id, server)?.close()
        return server
    }

    /**
     * 取会话的控制通道；进程重启或上一条消息结束后监听已关闭时，按记录里的端口重新绑定。
     * 注入脚本是无限退避重连，端口重新可用后会自己连回来。
     */
    private fun serverFor(job: JSONObject): FridaControlServer {
        val id = job.optString("id")
        servers[id]?.let { return it }
        val port = job.optInt("port", 0)
        if (port <= 0) throw FridaException("SESSION_INCOMPLETE", "会话 $id 没有记录控制端口，请重新 prepare")
        return startServer(id, port, job.optString("token"))
    }

    // ---- guest / adb 命令 ----

    private fun guestOf(file: File): String {
        val relative = file.relativeTo(hostWorkspace).invariantSeparatorsPath
        return "$guestWorkspace/$relative"
    }

    private fun guest(command: String, timeoutSeconds: Long = GUEST_TIMEOUT_SECONDS, maxOutputBytes: Int = 128 * 1024): ProgrammaticCommandResult =
        terminal.runProgrammatic(
            identity = "",
            environment = "linux",
            command = command,
            timeoutSeconds = timeoutSeconds,
            maxOutputBytes = maxOutputBytes,
        )

    private fun adb(
        command: String,
        timeoutSeconds: Long = ADB_TIMEOUT_SECONDS,
        stdin: ByteArray? = null,
        maxOutputBytes: Int = 256 * 1024,
    ): ProgrammaticCommandResult = terminal.runProgrammatic(
        identity = "",
        environment = "android",
        command = command,
        timeoutSeconds = timeoutSeconds,
        stdin = stdin,
        maxOutputBytes = maxOutputBytes,
    )

    private fun guestOrFail(
        stage: String,
        command: String,
        timeoutSeconds: Long = GUEST_TIMEOUT_SECONDS,
        maxOutputBytes: Int = 128 * 1024,
    ): ProgrammaticCommandResult {
        val result = guest(command, timeoutSeconds, maxOutputBytes)
        if (!result.succeeded) {
            throw FridaException(result.errorCode ?: "STAGE_FAILED", "$stage 失败：${detail(result)}")
        }
        return result
    }

    private fun adbOrFail(
        stage: String,
        command: String,
        timeoutSeconds: Long = ADB_TIMEOUT_SECONDS,
        stdin: ByteArray? = null,
    ): ProgrammaticCommandResult {
        val result = adb(command, timeoutSeconds, stdin)
        if (!result.succeeded) {
            throw FridaException(result.errorCode ?: "STAGE_FAILED", "$stage 失败：${detail(result)}")
        }
        return result
    }

    /** 失败说明只留一段能定位问题的证据：退出码 + stderr 尾部，stderr 为空时退回 stdout 尾部。 */
    private fun detail(result: ProgrammaticCommandResult): String {
        val stderr = result.stderr.decodeToString().trim()
        val stdout = result.stdout.decodeToString().trim()
        val text = stderr.ifEmpty { stdout }
        val tail = if (text.length > 800) text.takeLast(800) else text
        val truncated = if (result.stdoutTruncated || result.stderrTruncated) "（输出已截断）" else ""
        return "exit=${result.exitCode}$truncated" + if (tail.isEmpty()) "" else "：$tail"
    }

    /**
     * 握手超时时能拿出来的一点点设备侧证据：只取两个注入相关标签的尾部。
     * 拉日志本身失败（vivo 会按 UID 限流）时照实说，不把它当成"没有日志"。
     */
    private fun recentFridaLog(): String {
        val result = adb("logcat -d -t 200 -s EtaFrida Frida", timeoutSeconds = 30)
        val text = result.stdout.decodeToString().trim()
        if (!result.succeeded) return "读取失败（${result.errorCode ?: "exit=${result.exitCode}"}）"
        if (text.isEmpty()) return "过滤标签 EtaFrida/Frida 无输出"
        return text.takeLast(1200)
    }

    // ---- 会话文件 ----

    private fun newSessionId(): String {
        repeat(32) {
            val id = randomHex(4)
            if (!File(rootHost, id).exists()) return id
        }
        throw FridaException("SESSION_CREATE_FAILED", "无法生成不重复的会话编号")
    }

    private fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        val out = StringBuilder(data.size * 2)
        for (byte in data) out.append(String.format("%02x", byte.toInt() and 0xff))
        return out.toString()
    }

    private fun sessionDir(sessionId: String): File {
        val id = sessionId.trim()
        if (id.isEmpty() || '/' in id || '\\' in id || id == "." || id == "..") {
            throw FridaException("INVALID_ARGUMENT", "会话编号不合法：$sessionId")
        }
        return File(rootHost, id)
    }

    private fun readJob(dir: File): JSONObject? {
        val file = File(dir, JOB)
        if (!file.isFile) return null
        return try {
            JSONObject(file.readText())
        } catch (_: Exception) {
            null
        }
    }

    private fun writeJob(dir: File, job: JSONObject) {
        dir.mkdirs()
        val target = File(dir, JOB)
        val temporary = File(dir, "$JOB.tmp")
        temporary.writeText(job.toString(2))
        if (!temporary.renameTo(target)) {
            target.delete()
            if (!temporary.renameTo(target)) {
                temporary.delete()
                throw FridaException("SESSION_WRITE_FAILED", "会话记录写入失败：${target.absolutePath}")
            }
        }
    }

    /**
     * apktool 解出来的清单元数据先规整一遍再回编译：资源包名为空时 apktool 会把空串交给 aapt2，
     * 后者断言失败直接 abort（exit 134）。没有资源包就没有改名对象，返回 null 表示「无资源包」。
     */
    private fun normalizeResourcesInfo(decoded: File): String? {
        val file = File(decoded, "apktool.yml")
        if (!file.isFile) return null
        val original = file.readText()
        val normalized = FridaApktoolMetadata.normalizeResourcesInfo(original)
        if (normalized.yaml != original) file.writeText(normalized.yaml)
        return normalized.resourcesPackage
    }

    private fun summaryOf(job: JSONObject): JSONObject = JSONObject()
        .put("id", job.optString("id"))
        .put("package", job.optString("package"))
        .put("target_package", job.optString("target_package"))
        .put("state", job.optString("state"))
        .put("port", job.optInt("port"))
        .put("pid", job.optInt("pid"))
        .put("display_id", job.optInt("display_id"))
        .put("created_at", job.optLong("created_at"))
        .put("updated_at", job.optLong("updated_at"))
        .put("apk_size", job.optLong("apk_size"))
        .put("apk_sha256", job.optString("apk_sha256"))
        .put("abis", job.optJSONArray("abis") ?: JSONArray())
        .put("source", job.optString("source"))
        .put("resources_package", job.optString("resources_package"))
        // 重打包的可核对项：模型据此确认清单已改名、注入条目都在，而不是只看一句「已生成」。
        .put("provider_authority", job.optString("provider_authority"))
        .put("expanded_names", job.optInt("expanded_names"))
        .put("entries_kept", job.optInt("entries_kept"))
        .put("entries_stored_converted", job.optInt("entries_stored_converted"))
        .put("bootstrap_dex", job.optString("bootstrap_dex"))

    // ---- 注入脚本与配置 ----

    private fun gadgetConfig(): String =
        "{\"interaction\":{\"type\":\"script\",\"path\":\"libgadgetscript.so\"},\"log\":{\"level\":\"info\",\"type\":\"stdout\"}}"

    /**
     * gadget 的 script 模式只负责加载文件，不给脚本传参，端口与令牌只能烘焙进脚本文本。
     * 脚本是 frida-compile 资源包（首字节是清单头），不许在开头拼接，按定长占位槽就地覆写。
     */
    private fun scriptWithConfig(port: Int, token: String): ByteArray {
        val config = JSONObject()
            .put("host", "127.0.0.1")
            .put("port", port)
            .put("token", token)
            .put("readOnly", false)
            .toString()
        return try {
            FridaAgentBundle.withConfig(FridaAssets.read(context, FridaAssets.AGENT), config)
        } catch (invalid: FridaAgentBundle.BundleException) {
            throw FridaException(invalid.code, invalid.message ?: "注入脚本不可用")
        }
    }

    private fun copyLocal(source: File, target: File) {
        source.inputStream().use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output)
            }
        }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val bytes = digest.digest()
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) out.append(String.format("%02x", byte.toInt() and 0xff))
        return out.toString()
    }

    private fun q(value: String): String = shellQuote(value)
}
