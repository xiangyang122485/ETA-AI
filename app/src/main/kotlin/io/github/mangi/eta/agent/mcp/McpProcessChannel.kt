package io.github.mangi.eta.agent.mcp

import android.content.Context
import android.system.Os
import android.system.OsConstants
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.ProotCommandBuilder
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.plugin.ExecutionProcessStarter
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 一条 stdio 子进程的最小可见面：两股流、错误输出末尾、活着与否、收得回来。 */
internal interface McpChildProcess {
    /** 写给子进程 stdin。 */
    val toChild: OutputStream

    /** 读子进程 stdout。 */
    val fromChild: InputStream

    /** 子进程 stderr 的末尾内容，只用于把失败原因说清楚。 */
    fun stderrTail(): String

    fun isAlive(): Boolean

    /** 等子进程退出；返回退出码，超时仍活着返回 null。 */
    fun waitForExit(timeoutMs: Long): Int?

    fun destroy()
}

internal fun interface McpProcessStarter {
    fun start(argv: List<String>, environment: Map<String, String>): McpChildProcess
}

/** 两个宿主共用的环境变量名校验；键名进不了内核，命令行再正确也起不来。 */
private fun checkedEnvironment(environment: Map<String, String>): Map<String, String> {
    environment.forEach { (name, _) ->
        require(McpCommandLine.validEnvironmentName(name)) { "MCP 环境变量名不合法" }
    }
    return environment
}

/** 安卓原生宿主的命令定位：不经过第二个 shell，直接把 argv[0] 落成一个可执行文件路径。 */
internal object McpNativeLaunch {
    /** 系统自带的可执行目录，以及随安装包带进来的那一档（免 Root 的 PRoot 组件就从这里执行）。 */
    fun searchDirectories(nativeLibraryDir: String?): List<String> =
        SYSTEM_DIRECTORIES + listOfNotNull(nativeLibraryDir?.takeIf { it.isNotBlank() })

    /**
     * argv[0] 含斜杠时按写下的路径执行、不做搜索；裸命令名按 [searchDirectories] 的顺序取第一个可执行文件。
     *
     * 找不到时把搜过的目录一并说出去——只回一句"启动失败"的话，用户无法判断这条命令属于哪个宿主。
     */
    fun resolve(
        argv: List<String>,
        searchDirectories: List<String>,
        canExecute: (String) -> Boolean,
    ): List<String> {
        require(argv.isNotEmpty()) { "MCP 启动命令不能为空" }
        val command = argv.first()
        if (command.contains('/')) return argv
        val directory = searchDirectories.firstOrNull { canExecute("$it/$command") }
            ?: error(
                "安卓原生环境里找不到可执行的 $command，已查找 " +
                    searchDirectories.joinToString("、") +
                    "；这条命令由附加 Linux 环境提供时，把运行环境改成 Linux 环境",
            )
        return listOf("$directory/$command") + argv.drop(1)
    }

    private val SYSTEM_DIRECTORIES = listOf("/system/bin", "/system/xbin", "/vendor/bin")
}

/**
 * 默认宿主：由 App 自己的 UID 直接起子进程，不依赖任何附加运行环境。
 *
 * 子进程继承 App 的环境变量再叠上设置里写的键值，工作目录与附加 Linux 环境档用的同一个，
 * 这样同一份命令在两个宿主里写相对路径时落在同一个地方。
 */
internal class McpNativeProcessStarter(
    private val context: Context = McpServerRepository.context(),
) : McpProcessStarter {
    override fun start(argv: List<String>, environment: Map<String, String>): McpChildProcess {
        val resolved = McpNativeLaunch.resolve(
            argv = argv,
            searchDirectories = McpNativeLaunch.searchDirectories(context.applicationInfo?.nativeLibraryDir),
            canExecute = { File(it).canExecute() },
        )
        val builder = ProcessBuilder(resolved)
        checkedEnvironment(environment).forEach { (name, value) -> builder.environment()[name] = value }
        builder.directory(File(TerminalRuntime.userWorkspacePath).apply { mkdirs() })
        val process = try {
            builder.start()
        } catch (failure: Throwable) {
            error("stdio MCP 服务器启动失败：${failure.message?.take(200) ?: "未知原因"}（安卓原生环境执行 ${resolved.first()}）")
        }
        return JavaProcessChild(process)
    }
}

/** 附加档：在 App 自带的 Linux 环境里起 stdio MCP 服务器，命令行经 PRoot 进入 guest，标准输入输出直连。 */
internal class McpGuestProcessStarter(
    private val context: Context = McpServerRepository.context(),
) : McpProcessStarter {
    override fun start(argv: List<String>, environment: Map<String, String>): McpChildProcess {
        val distribution = LinuxEnvironmentSettingsRepository.current(context)
        val rootfs = LinuxEnvironmentPaths.rootfsDir(context, distribution).absolutePath
        if (!ProotCommandBuilder.available()) {
            error("当前设备没有可用的免 Root Linux 运行组件，无法启动 stdio MCP 服务器")
        }
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs)) {
            error("Linux 环境尚未安装，无法启动 stdio MCP 服务器")
        }
        val executable = argv.first()
        val guestCommand = buildString {
            checkedEnvironment(environment).forEach { (name, value) ->
                // PRoot 用 `env -i` 清空过环境，只能把变量写在 guest 的这条命令里。
                append("export ").append(name).append('=').append(shellQuote(value)).append("; ")
            }
            // 目录里大量条目是 npx/uvx，而 Node/uv 属于可选运行时；缺了只会得到一句
            // "sh: npx: not found"，用户不知道是环境没装还是命令写错。
            append("command -v ").append(shellQuote(executable)).append(" >/dev/null 2>&1 || { ")
            append("echo ").append(
                shellQuote(
                    "Eta: Linux 环境里找不到 $executable；请先在扩展市场安装对应运行时（npx/uvx 需要 Node.js/uv）后再试",
                ),
            ).append(" >&2; exit 127; }; ")
            append("exec ")
            append(McpCommandLine.toShellWords(argv))
        }
        val payload = ProotCommandBuilder.payload(rootfs, guestCommand)
        // 部分机型的 java.lang.Process 实现取不到 pid（反射失败），启动时让 shell 自己写一份，
        // close 时才能找到整棵树；外层 exec 保证写下的 pid 与持有进程是同一个。
        val pidFile = File(context.cacheDir, "mcp-stdio-${UUID.randomUUID()}.pid")
        val process = try {
            ProcessBuilder(
                "sh",
                "-c",
                "echo \$\$ > ${shellQuote(pidFile.absolutePath)}; exec sh -c ${shellQuote(payload)}",
            ).start()
        } catch (failure: Throwable) {
            pidFile.delete()
            error("stdio MCP 服务器启动失败：${failure.message?.take(200) ?: "未知原因"}")
        }
        return JavaProcessChild(process, pidFile)
    }
}

internal class McpPluginProcessStarter(
    private val starter: ExecutionProcessStarter,
) : McpProcessStarter {
    override fun start(argv: List<String>, environment: Map<String, String>): McpChildProcess {
        val process = starter.start(argv, environment)
        return object : McpChildProcess {
            override val toChild get() = process.stdin
            override val fromChild get() = process.stdout
            override fun stderrTail(): String = process.stderrTail()
            override fun isAlive(): Boolean = process.isAlive()
            override fun waitForExit(timeoutMs: Long): Int? = process.waitForExit(timeoutMs)
            override fun destroy() = process.close()
        }
    }
}

private class JavaProcessChild(
    private val process: Process,
    private val rootPidFile: File? = null,
) : McpChildProcess {
    private val tailLock = Any()
    private val tail = StringBuilder()

    init {
        Thread {
            runCatching {
                val buffer = ByteArray(8_192)
                while (true) {
                    val read = process.errorStream.read(buffer)
                    if (read == -1) break
                    synchronized(tailLock) {
                        tail.append(String(buffer, 0, read, Charsets.UTF_8))
                        if (tail.length > STDERR_TAIL_CHARS) {
                            tail.delete(0, tail.length - STDERR_TAIL_CHARS)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; name = "eta-mcp-stdio-stderr" }.start()
    }

    override val toChild: OutputStream get() = process.outputStream

    override val fromChild: InputStream get() = process.inputStream

    override fun stderrTail(): String = synchronized(tailLock) { tail.toString() }

    override fun isAlive(): Boolean = process.isAlive

    override fun waitForExit(timeoutMs: Long): Int? =
        if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) process.exitValue() else null

    override fun destroy() {
        runCatching { process.closeStreamsSafely() }
        // 持有的往往只是外层 sh，proot 与 guest JVM 是它的子孙；只杀持有进程会让它们挂到 init 继续跑。
        // pid 优先取启动时记下的文件（反射在部分机型上取不到），并核对它仍是我们直接起的进程，
        // 避免 pid 复用后误杀别人。子进程叶子优先 SIGKILL，根进程也直接 SIGKILL，
        // 不依赖 Process.destroy() 是否及时生效。
        runCatching {
            val rootPid = childRootPid(
                recordedPid = runCatching { rootPidFile?.readText()?.trim()?.toLongOrNull() }.getOrNull(),
                reflectedPid = heldProcessPid(process),
                ppidOf = ::readProcessPpid,
                selfPid = android.os.Process.myPid().toLong(),
            )
            if (rootPid != null) {
                val order = ProcessTreeKill.descendantKillOrder(rootPid, ::readProcessPpid, ::listProcessPids)
                order.forEach { pid -> runCatching { Os.kill(pid.toInt(), OsConstants.SIGKILL) } }
                runCatching { Os.kill(rootPid.toInt(), OsConstants.SIGKILL) }
                AndroidAgentLogger.info("MCP stdio channel killed: root=$rootPid descendants=${order.size}")
            } else {
                AndroidAgentLogger.info("MCP stdio channel root unknown; only closing the held process")
            }
        }
        process.destroy()
        if (!process.waitFor(2_000L, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        rootPidFile?.delete()
    }

    private fun Process.closeStreamsSafely() {
        listOf(outputStream, inputStream, errorStream).forEach { stream ->
            runCatching { stream.close() }
        }
    }

    private companion object {
        const val STDERR_TAIL_CHARS = 4_000
    }
}

/**
 * 收掉一棵子进程树时的击杀顺序：先按父子关系快照出全部子孙，再叶子优先返回。
 *
 * 反转前序遍历保证每个子孙都排在其祖先之前，于是逐个 SIGKILL 时不会先把父进程杀了、
 * 让子进程挂到 init 变成无人回收的孤儿。纯算法不碰 /proc 与信号，便于离机核验顺序。
 */
internal object ProcessTreeKill {
    fun descendantKillOrder(
        rootPid: Long,
        ppidOf: (Long) -> Long?,
        allPids: () -> List<Long>,
    ): List<Long> {
        val children = mutableMapOf<Long, MutableList<Long>>()
        allPids().forEach { pid ->
            val ppid = ppidOf(pid) ?: return@forEach
            children.getOrPut(ppid) { mutableListOf() }.add(pid)
        }
        val order = mutableListOf<Long>()
        val stack = ArrayDeque<Long>()
        stack.addLast(rootPid)
        while (stack.isNotEmpty()) {
            val parent = stack.removeLast()
            children[parent]?.forEach { child ->
                order.add(child)
                stack.addLast(child)
            }
        }
        return order.reversed()
    }
}

private fun listProcessPids(): List<Long> =
    File("/proc").listFiles()?.mapNotNull { it.name.toLongOrNull() } ?: emptyList()

/**
 * 挑出可以整棵收掉的根进程：启动时记下的 pid 优先，反射取到的作兜底；
 * 只有它的 ppid 仍是我们自己时才认，避免 pid 复用后误杀无关进程。
 */
internal fun childRootPid(
    recordedPid: Long?,
    reflectedPid: Long?,
    ppidOf: (Long) -> Long?,
    selfPid: Long,
): Long? {
    val candidate = recordedPid ?: reflectedPid ?: return null
    return if (ppidOf(candidate) == selfPid) candidate else null
}

// Process.pid() 在编译期 SDK 桩里解析不到，但设备运行时自 API 34 起公开可用；反射取，取不到就退回只收持有进程。
private fun heldProcessPid(process: Process): Long? = runCatching {
    process.javaClass.getMethod("pid").invoke(process) as Long
}.getOrNull()

private fun readProcessPpid(pid: Long): Long? {
    val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return null
    // comm 字段可能含空格与括号，用最后一个 ')' 定位其后的字段：state 在前、ppid 紧随。
    val close = stat.lastIndexOf(')')
    if (close < 0 || close + 1 >= stat.length) return null
    return stat.substring(close + 1).trim().split(Regex("\\s+")).getOrNull(1)?.toLongOrNull()
}