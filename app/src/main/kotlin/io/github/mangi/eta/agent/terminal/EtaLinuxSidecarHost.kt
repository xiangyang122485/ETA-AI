package io.github.mangi.eta.agent.terminal

import android.content.Context
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfiles
import io.github.mangi.eta.agent.terminal.linux.linuxPackageProfileReady
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.kernel.EtaNodeSidecarKernel
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtaSidecarHostBridge
import io.github.mangi.eta.plugin.EtaSidecarPluginDeployer
import io.github.mangi.eta.plugin.EtapPackageLoader
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.SidecarPluginConfigRepository
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.json.JSONArray
import org.json.JSONObject

/** 内置 Linux 侧车宿主的可观察状态；与 HTTP 探活状态互补，用来区分具体缺失项。 */
internal data class EtaLinuxSidecarHostState(
    val linuxEnvironmentReady: Boolean = false,
    val nodeReady: Boolean = false,
    val running: Boolean = false,
    val taskId: String? = null,
    val distribution: String? = null,
    val error: String? = null,
    val detail: String? = null,
)

/**
 * 在 Eta 自己的 Alpine/Debian 环境中托管 Node 侧车进程：
 * 脚本与令牌放在 rootfs 的 /opt/eta-sidecar（宿主私有目录，不依赖 Termux 或共享存储）；
 * 进程复用终端的分离任务托管器，App 重启后按 taskId 重新认领，关闭开关时停止进程。
 */
internal object EtaLinuxSidecarHost {
    private data class SidecarDeployment(
        val digest: String,
        val pluginDigests: Map<String, String>,
        val scriptChanged: Boolean,
        val tokenChanged: Boolean,
    )

    private const val PREFS = "eta_sidecar_host"
    private const val KEY_TASK_ID = "task_id"
    private const val KEY_DISTRIBUTION = "distribution"
    private const val KEY_PLUGINS_DIGEST = "plugins_digest"
    private const val KEY_PLUGIN_DIGESTS = "plugin_digests"
    private const val RECORDS_FILE = "sidecar-daemon.json"
    private const val SCRIPT_ASSET = "sidecar/eta-sidecar.mjs"
    private const val HOST_DIR = "/opt/eta-sidecar"
    private const val GUEST_SCRIPT = "$HOST_DIR/eta-sidecar.mjs"
    private const val GUEST_TOKEN_FILE = "$HOST_DIR/token"
    private const val GUEST_HOST_TOKEN_FILE = "$HOST_DIR/host-token"
    private const val GUEST_PLUGINS_DIR = "$HOST_DIR/plugins"
    private const val GUEST_DATA_DIR = "$HOST_DIR/plugin-data"
    private const val SAMPLE_MANIFEST_ASSET = "sidecar/plugins/eta.sample.text/plugin.json"
    private const val SAMPLE_SCRIPT_ASSET = "sidecar/plugins/eta.sample.text/index.mjs"
    private const val GUEST_CWD = "/workspace"
    private const val DEFAULT_PORT = 17890
    private const val HEALTH_POLL_ATTEMPTS = 32
    private const val HEALTH_POLL_INTERVAL_MS = 250L
    private const val EXISTING_HEALTH_POLL_ATTEMPTS = 12

    fun inspect(context: Context): EtaLinuxSidecarHostState {
        val app = context.applicationContext
        val distribution = LinuxEnvironmentSettingsRepository.current(app)
        val rootfs = LinuxEnvironmentPaths.rootfsDir(app, distribution)
        val envReady = LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)
        val nodeReady = envReady && linuxPackageProfileReady(rootfs, LinuxPackageProfiles.NODE)
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val taskId = prefs.getString(KEY_TASK_ID, null)
        return EtaLinuxSidecarHostState(
            linuxEnvironmentReady = envReady,
            nodeReady = nodeReady,
            running = taskId != null,
            taskId = taskId,
            distribution = distribution.wireName,
        )
    }

    /** 确保内置侧车已启动并探活；可重复调用，已有存活进程时只做复核与必要的重启。 */
    fun ensureStarted(context: Context, endpoint: String, token: String): EtaLinuxSidecarHostState {
        val app = context.applicationContext
        val distribution = LinuxEnvironmentSettingsRepository.current(app)
        val rootfs = LinuxEnvironmentPaths.rootfsDir(app, distribution)
        val envReady = LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)
        val nodeReady = envReady && linuxPackageProfileReady(rootfs, LinuxPackageProfiles.NODE)
        val baseState = EtaLinuxSidecarHostState(
            linuxEnvironmentReady = envReady,
            nodeReady = nodeReady,
            distribution = distribution.wireName,
        )
        if (!envReady) return baseState.copy(error = "LINUX_ENVIRONMENT_NOT_READY", detail = rootfs.absolutePath)
        if (!nodeReady) return baseState.copy(error = "NODE_RUNTIME_MISSING", detail = distribution.wireName)
        val hostBridge = try {
            EtaSidecarHostBridge.ensureStarted(app)
        } catch (bridgeError: Throwable) {
            return baseState.copy(
                error = "HOST_BRIDGE_FAILED",
                detail = bridgeError.message?.take(160) ?: bridgeError.javaClass.simpleName,
            )
        }

        val deployment = try {
            prepareRootfs(app, rootfs, token, hostBridge)
        } catch (prepError: Throwable) {
            return baseState.copy(
                error = "HOST_WRITE_FAILED",
                detail = prepError.message?.take(160) ?: prepError.javaClass.simpleName,
            )
        }
        val supervisor = supervisor(app, rootfs)
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val port = portOf(endpoint)
        val normalizedEndpoint = "http://127.0.0.1:$port"

        val existingId = prefs.getString(KEY_TASK_ID, null)
        if (!existingId.isNullOrBlank()) {
            val status = runCatching {
                supervisor.list().firstOrNull { it.task.id == existingId && it.task.environment == distribution.terminalEnvironment }
            }.getOrNull()
            val digestMatches = prefs.getString(KEY_PLUGINS_DIGEST, null) == deployment.digest
            val previousPlugins = decodePluginDigests(prefs.getString(KEY_PLUGIN_DIGESTS, null))
            val hotReloadable = !deployment.scriptChanged && !deployment.tokenChanged
            val bridgeReconfigured = status?.running == true && hotReloadable &&
                waitForHealth(normalizedEndpoint, token, EXISTING_HEALTH_POLL_ATTEMPTS) &&
                runCatching {
                    EtaNodeSidecarKernel(
                        endpoint = normalizedEndpoint,
                        token = token,
                        timeoutMs = 1200,
                    ).call(
                        "host.configure",
                        JSONObject()
                            .put("callbackUrl", hostBridge.callbackUrl)
                            .put("token", hostBridge.token)
                            .toString(),
                    )
                }.isSuccess
            if (bridgeReconfigured) {
                if (digestMatches && previousPlugins == deployment.pluginDigests) {
                    return baseState.copy(running = true, taskId = existingId)
                }
                if (digestMatches && previousPlugins == null) {
                    prefs.edit()
                        .putString(KEY_PLUGIN_DIGESTS, encodePluginDigests(deployment.pluginDigests))
                        .apply()
                    return baseState.copy(running = true, taskId = existingId)
                }
                val targets = previousPlugins?.let {
                    EtaSidecarPluginDeployer.changedPluginIds(it, deployment.pluginDigests)
                }
                val params = if (targets != null && targets.isNotEmpty()) {
                    JSONObject().put("plugins", JSONArray(targets)).toString()
                } else {
                    "{}"
                }
                val reloaded = runCatching {
                    EtaNodeSidecarKernel(
                        endpoint = normalizedEndpoint,
                        token = token,
                        timeoutMs = EtaNodeSidecarKernel.PLUGIN_CALL_TIMEOUT_MS,
                    ).call("plugins.reload", params)
                }.isSuccess
                if (reloaded) {
                    prefs.edit()
                        .putString(KEY_TASK_ID, existingId)
                        .putString(KEY_DISTRIBUTION, distribution.wireName)
                        .putString(KEY_PLUGINS_DIGEST, deployment.digest)
                        .putString(KEY_PLUGIN_DIGESTS, encodePluginDigests(deployment.pluginDigests))
                        .apply()
                    return baseState.copy(running = true, taskId = existingId)
                }
            }
            runCatching { supervisor.stop(existingId) }
            prefs.edit().remove(KEY_TASK_ID).remove(KEY_DISTRIBUTION).remove(KEY_PLUGINS_DIGEST).remove(KEY_PLUGIN_DIGESTS).apply()
        }

        val command = "exec node $GUEST_SCRIPT --port $port --token-file $GUEST_TOKEN_FILE --plugins $GUEST_PLUGINS_DIR --data-dir $GUEST_DATA_DIR --host-callback ${hostBridge.callbackUrl} --host-token-file $GUEST_HOST_TOKEN_FILE"
        val identity = if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) == LinuxExecutionBackend.PROOT) {
            ExecutionIdentity.USER
        } else {
            ExecutionIdentity.ROOT
        }
        val started = supervisor.start(
            command = command,
            cwd = GUEST_CWD,
            identity = identity,
            environment = distribution.terminalEnvironment,
            commandTask = false,
            description = "Eta Node 侧车",
        )
        val task = when (started) {
            is DaemonStartResult.Started -> started.task
            is DaemonStartResult.Failed -> return baseState.copy(
                error = "START_FAILED",
                detail = "${started.code}: ${started.message}",
            )
        }
        prefs.edit()
            .putString(KEY_TASK_ID, task.id)
            .putString(KEY_DISTRIBUTION, distribution.wireName)
            .putString(KEY_PLUGINS_DIGEST, deployment.digest)
            .putString(KEY_PLUGIN_DIGESTS, encodePluginDigests(deployment.pluginDigests))
            .apply()

        val deadlineAttempts = HEALTH_POLL_ATTEMPTS
        repeat(deadlineAttempts) { index ->
            if (waitForHealth(normalizedEndpoint, token, 1)) {
                return baseState.copy(running = true, taskId = task.id)
            }
            val record = runCatching { supervisor.findTask(task.id) }.getOrNull()
            if (record?.completedAt != null || record?.exitCode != null) {
                val tail = runCatching { supervisor.readLogs(task.id, 1600).text }.getOrDefault("").trim()
                runCatching { supervisor.stop(task.id) }
                prefs.edit().remove(KEY_TASK_ID).remove(KEY_DISTRIBUTION).remove(KEY_PLUGINS_DIGEST).remove(KEY_PLUGIN_DIGESTS).apply()
                return baseState.copy(
                    error = "START_FAILED",
                    detail = tail.ifBlank { "进程提前退出（exit=${record.exitCode}）" }.take(160),
                )
            }
            if (index < deadlineAttempts - 1) Thread.sleep(HEALTH_POLL_INTERVAL_MS)
        }
        return baseState.copy(
            running = false,
            taskId = task.id,
            error = "START_TIMEOUT",
            detail = "Node 侧车在 ${HEALTH_POLL_ATTEMPTS * HEALTH_POLL_INTERVAL_MS / 1000} 秒内未通过健康检查",
        )
    }

    /** 停止当前托管的内置侧车；无记录或已退出时静默成功。 */
    fun stop(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val taskId = prefs.getString(KEY_TASK_ID, null)
        if (!taskId.isNullOrBlank()) {
            val distribution = prefs.getString(KEY_DISTRIBUTION, null)
                ?.let { wire -> LinuxDistribution.entries.firstOrNull { it.wireName == wire } }
                ?: LinuxEnvironmentSettingsRepository.current(app)
            val rootfs = LinuxEnvironmentPaths.rootfsDir(app, distribution)
            runCatching { supervisor(app, rootfs).stop(taskId) }
        }
        prefs.edit().remove(KEY_TASK_ID).remove(KEY_DISTRIBUTION).remove(KEY_PLUGINS_DIGEST).remove(KEY_PLUGIN_DIGESTS).apply()
        runCatching { EtaSidecarHostBridge.stop() }
    }

    private fun supervisor(app: Context, rootfs: File): DetachedTaskSupervisor = DetachedTaskSupervisor(
        logger = AndroidAgentLogger,
        recordsFile = File(app.filesDir, RECORDS_FILE),
        linuxRootfsPath = rootfs.absolutePath,
    )

    /** 写入侧车脚本、令牌和插件目录，返回部署摘要与按插件划分的摘要。 */
    private fun prepareRootfs(
        app: Context,
        rootfs: File,
        token: String,
        hostBridge: EtaSidecarHostBridge.Endpoint,
    ): SidecarDeployment {
        val dir = File(rootfs, "opt/eta-sidecar")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建侧车目录")
        val script = File(dir, "eta-sidecar.mjs")
        val source = readAsset(app, SCRIPT_ASSET)
        val previousScript = if (script.isFile) runCatching { script.readText() }.getOrNull() else null
        val scriptChanged = previousScript != source
        if (scriptChanged) {
            script.writeText(source)
        }
        val tokenFile = File(dir, "token")
        val previousToken = runCatching { tokenFile.readText().trim() }.getOrNull()
        val tokenChanged = previousToken != token
        if (tokenChanged) {
            tokenFile.writeText(token)
        }
        val hostTokenFile = File(dir, "host-token")
        if (runCatching { hostTokenFile.readText().trim() }.getOrNull() != hostBridge.token) {
            hostTokenFile.writeText(hostBridge.token)
        }
        runCatching {
            Files.setPosixFilePermissions(script.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            Files.setPosixFilePermissions(tokenFile.toPath(), PosixFilePermissions.fromString("rw-------"))
            Files.setPosixFilePermissions(hostTokenFile.toPath(), PosixFilePermissions.fromString("rw-------"))
        }.onFailure {
            tokenFile.setReadable(false, false)
            tokenFile.setReadable(true, true)
            tokenFile.setWritable(true, true)
            hostTokenFile.setReadable(false, false)
            hostTokenFile.setReadable(true, true)
            hostTokenFile.setWritable(true, true)
        }
        val bundles = collectEtapSidecarBundles(app)
        val desired = EtaSidecarPluginDeployer.desiredFiles(
            bundles = bundles,
            sampleManifest = readAsset(app, SAMPLE_MANIFEST_ASSET),
            sampleScript = readAsset(app, SAMPLE_SCRIPT_ASSET),
        )
        val desiredBinary = EtaSidecarPluginDeployer.desiredBinaryFiles(bundles)
        val pluginsDir = File(dir, "plugins")
        if (!pluginsDir.isDirectory && !pluginsDir.mkdirs()) throw IOException("无法创建侧车插件目录")
        val desiredTop = (desired.keys + desiredBinary.keys).map { it.substringBefore('/') }.toSet()
        pluginsDir.listFiles()?.forEach { child ->
            if (child.name !in desiredTop) child.deleteRecursively()
        }
        pluginsDir.listFiles()?.filter { it.isDirectory }?.forEach { top ->
            top.walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = file.relativeTo(pluginsDir).path.replace(File.separatorChar, '/')
                val pluginRelative = relative.substringAfter('/', "")
                val npmInstalled = pluginRelative.startsWith("node_modules/") || pluginRelative.contains("/node_modules/")
                if (relative !in desired && relative !in desiredBinary && !npmInstalled) file.delete()
            }
            top.walkBottomUp().filter { it != top && it.isDirectory && it.listFiles().isNullOrEmpty() }.forEach { it.delete() }
        }
        val rootPath = pluginsDir.canonicalFile.toPath()
        for ((relative, content) in desired) {
            val target = File(pluginsDir, relative).canonicalFile
            if (!target.toPath().startsWith(rootPath)) throw IOException("侧车插件路径越界")
            val parent = target.parentFile ?: throw IOException("侧车插件目录无效")
            if (!parent.isDirectory && !parent.mkdirs()) throw IOException("无法创建侧车插件目录")
            if (!target.isFile || runCatching { target.readText() }.getOrNull() != content) {
                target.writeText(content)
            }
            runCatching {
                Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            }
        }
        for ((relative, content) in desiredBinary) {
            val target = File(pluginsDir, relative).canonicalFile
            if (!target.toPath().startsWith(rootPath)) throw IOException("侧车插件路径越界")
            val parent = target.parentFile ?: throw IOException("侧车插件目录无效")
            if (!parent.isDirectory && !parent.mkdirs()) throw IOException("无法创建侧车插件目录")
            if (!target.isFile || runCatching { target.readBytes() }.getOrNull()?.contentEquals(content) != true) {
                target.writeBytes(content)
            }
            runCatching {
                Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            }
        }
        val pluginDigests = EtaSidecarPluginDeployer.pluginDigests(desired, desiredBinary)
        return SidecarDeployment(
            digest = EtaSidecarPluginDeployer.digest(desired, desiredBinary),
            pluginDigests = pluginDigests,
            scriptChanged = scriptChanged,
            tokenChanged = tokenChanged,
        )
    }

    private fun encodePluginDigests(digests: Map<String, String>): String {
        val json = JSONObject()
        digests.toSortedMap().forEach { (id, digest) -> json.put(id, digest) }
        return json.toString()
    }

    private fun decodePluginDigests(raw: String?): Map<String, String>? {
        if (raw.isNullOrBlank()) return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val result = sortedMapOf<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = json.optString(key)
            if (key.isNotBlank() && value.isNotBlank()) result[key] = value
        }
        return result
    }

    /**
     * 只部署已启用且获授 sidecar_plugin 能力的 ETAP 包所声明的侧车模块；
     * 未启用、未授权或清单无效的包不会把代码写进 rootfs 的插件目录。
     */
    private fun collectEtapSidecarBundles(app: Context): List<EtaSidecarPluginDeployer.Bundle> {
        val host = EtaKernel.pluginHost() ?: return emptyList()
        val repoDir = File(app.filesDir, "plugins/etap")
        val bundles = ArrayList<EtaSidecarPluginDeployer.Bundle>()
        host.status().asSequence()
            .filter { status ->
                status.external &&
                    status.state == PluginHost.PluginState.ENABLED &&
                    PluginCapability.SIDECAR_PLUGIN in host.grantedCapabilities(status.ownerId)
            }
            .forEach { status ->
                val packageFile = listOf(status.ownerId, status.implementationId).distinct()
                    .map { owner -> File(repoDir, "$owner.etap") }
                    .firstOrNull { it.isFile }
                    ?: return@forEach
                val definition = runCatching { EtapPackageLoader.load(packageFile) }.getOrNull()
                    ?: return@forEach
                if (definition.manifest.id != status.implementationId) return@forEach
                definition.sidecarPlugins.forEach { plugin ->
                    bundles += EtaSidecarPluginDeployer.Bundle(
                        ownerId = status.ownerId,
                        pluginId = plugin.id,
                        name = "${definition.manifest.name} · ${plugin.id}",
                        version = definition.manifest.version,
                        script = plugin.script,
                        provides = plugin.provides,
                        requires = plugin.requires,
                        timeoutMs = plugin.timeoutMs,
                        compat = plugin.compat,
                        entry = plugin.entry,
                        files = plugin.files,
                        binaryFiles = plugin.binaryFiles,
                        config = SidecarPluginConfigRepository.effectiveConfig(
                            app,
                            status.ownerId,
                            plugin.id,
                            plugin.config,
                        ),
                        installDependencies = plugin.installDependencies,
                        allowInstallScripts = plugin.allowInstallScripts,
                    )
                }
            }
        return bundles
    }

    private fun readAsset(app: Context, assetPath: String): String =
        app.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun portOf(endpoint: String): Int =
        runCatching { URI(EtaNodeSidecarKernel.normalizeEndpoint(endpoint)).port }.getOrDefault(DEFAULT_PORT)

    private fun waitForHealth(endpoint: String, token: String, attempts: Int): Boolean {
        val kernel = EtaNodeSidecarKernel(endpoint = endpoint, token = token, timeoutMs = 1200)
        repeat(attempts) { index ->
            if (runCatching { kernel.health().available }.getOrDefault(false)) return true
            if (index < attempts - 1) Thread.sleep(HEALTH_POLL_INTERVAL_MS)
        }
        return false
    }
}
