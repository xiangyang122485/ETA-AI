package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 一次 fork 在父进程这一端开的是三条管道（stdin / stdout / stderr）。子进程退出只关掉它自己那一端：
 * 我们这一端不关，就得等 GC 收尾，而这台机的前台服务里 fork 是按轮、按探针节拍一直在做的。
 *
 * 本仓已有的正确写法就是这条规矩的出处：`BoundedRootCommandExecutor` 不用 stdin 时当场
 * `process.outputStream.close()`，读流一律 `use`；`ShellProcessSupervisor` 发信号那条也先关 stdin。
 * 这里把同一套要求钉在"一次性命令"这些文件上：
 * - 起了进程就必须交代 stdin：要么 `redirectInput(` 换掉，要么 `outputStream.close()`；
 * - `readBytes()` 不许裸着读 `inputStream` / `errorStream`（它读完不关，父端那个 fd 就留下了）。
 *
 * **不在范围**：`agent/terminal/ShellProcessSupervisor.kt` 与 `agent/mcp/McpProcessChannel.kt` 那类
 * 长命会话——它们故意留着 stdin 往子进程里写（shell 命令 / JSON-RPC），
 * 由各自的收摊那一处（`reapProcess` / `JavaProcessChild.destroy`）统一关三条流。
 * 这条守卫按源码形状判，不证明运行时真关了 fd（装机后要数 `/proc/<pid>/fd` 才算实测）。
 */
class OneShotProcessStreamGuardTest {
    @Test
    fun everyOneShotForkHandsBackItsStdin() {
        val offenders = mutableListOf<String>()
        SCOPE.forEach { path ->
            functionsForking(path).forEach { (name, body) ->
                if (!body.contains("redirectInput(") && !body.contains("outputStream.close()")) {
                    offenders += "$path#$name 起了进程却没交代 stdin"
                }
            }
        }
        assertTrue(offenders.joinToString("\n"), offenders.isEmpty())
    }

    @Test
    fun processStreamsAreNeverReadWithoutClosing() {
        val offenders = mutableListOf<String>()
        SCOPE.forEach { path ->
            val text = read(path)
            val bodies = declaredBodies(text)
            BARE_READ.findAll(text).forEach { match ->
                val name = bodies.lastOrNull { it.first <= match.range.first && match.range.last < it.third }
                    ?.second
                    ?: "?"
                offenders += "$path#$name 裸读 ${match.value}"
            }
        }
        assertTrue(
            "readBytes() 读完不关流，父进程那个 fd 就一直挂着：\n" + offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test
    fun scopeStillCoversTheFilesThatFork() {
        // 新加一条 fork 却忘了进范围，上面两条就成了假绿：这里钉住"哪些文件必须被扫到"。
        val forkers = sourceFilesContainingFork()
        val missing = forkers - SCOPE - EXCLUDED_FROM_SCOPE
        assertTrue(
            "这些文件里有 fork，但既不在守卫范围也不在排除名单：$missing\n" +
                "（交互终端会话留 stdin 是故意的，进排除名单时要写清由谁收摊）",
            missing.isEmpty(),
        )
        SCOPE.forEach { path ->
            assertTrue("$path 已经不再 fork，范围该收了", functionsForking(path).isNotEmpty())
        }
    }

    private fun functionsForking(path: String): List<Pair<String, String>> {
        val text = read(path)
        return declaredBodies(text)
            .map { body -> body.second to text.substring(body.first, body.third) }
            .filter { (_, source) -> source.contains("ProcessBuilder(") || source.contains("getRuntime().exec(") }
    }

    /** 全仓所有带 fork 的文件；用来发现"新加了一条 fork 却没进守卫范围"。 */
    private fun sourceFilesContainingFork(): Set<String> {
        val root = File(sourceRoot(), PACKAGE)
        return root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                val text = file.readText()
                text.contains("ProcessBuilder(") || text.contains("getRuntime().exec(")
            }
            .map { it.relativeTo(root).path.replace(File.separatorChar, '/') }
            .toSet()
    }

    private fun read(path: String): String = File(File(sourceRoot(), PACKAGE), path).readText()

    /**
     * 顶层函数体，返回（体起始下标, 函数名, 体结束下标）。
     * 嵌套在其中的匿名回调（`object : Runnable { override fun run(…) }`）跟着外层算一份。
     */
    private fun declaredBodies(text: String): List<Triple<Int, String, Int>> {
        val results = mutableListOf<Triple<Int, String, Int>>()
        var consumedUntil = -1
        Regex("""\bfun\s+([A-Za-z0-9_.]+)\s*\(""")
            .findAll(text)
            .forEach { match ->
                if (match.range.first < consumedUntil) return@forEach
                val openParen = text.indexOf('(', match.range.first)
                val closeParen = matchingParen(text, openParen) ?: return@forEach
                val brace = text.indexOf('{', closeParen + 1)
                if (brace < 0) return@forEach
                // 签名与体之间出现 = 说明是表达式体（`fun a(): X = runCatching { … }`），
                // 它自己体首没有大括号，不跳过就会把下一支函数的体认领走，违规就报到错的名字上。
                if (text.substring(closeParen + 1, brace).contains("=")) return@forEach
                val end = matchingBrace(text, brace) ?: return@forEach
                consumedUntil = end + 1
                results += Triple(brace, match.groupValues[1].substringAfterLast('.'), end + 1)
            }
        return results
    }

    private fun matchingParen(text: String, openIndex: Int): Int? = matchingBracket(text, openIndex, '(', ')')

    private fun matchingBrace(text: String, openIndex: Int): Int? = matchingBracket(text, openIndex, '{', '}')

    private fun matchingBracket(text: String, openIndex: Int, open: Char, close: Char): Int? {
        var depth = 0
        for (index in openIndex until text.length) {
            when (text[index]) {
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        return null
    }

    private fun sourceRoot(): File {
        var base: File? = File(System.getProperty("user.dir"))
        while (base != null) {
            val nested = File(base, "app/src/main/kotlin")
            if (File(nested, "$PACKAGE/agent/terminal/ShellProcessSupervisor.kt").isFile) return nested
            val flat = File(base, "src/main/kotlin")
            if (File(flat, "$PACKAGE/agent/terminal/ShellProcessSupervisor.kt").isFile) return flat
            base = base.parentFile
        }
        error("找不到 app/src/main/kotlin（工作目录 ${System.getProperty("user.dir")}）")
    }

    private companion object {
        const val PACKAGE = "io/github/mangi/eta"
        val SCOPE = setOf(
            "agent/device/BoundedRootCommandExecutor.kt",
            "agent/device/PrivilegedShell.kt",
            "agent/device/ShellDeviceBackend.kt",
            "agent/display/AdbDisplayHost.kt",
            "agent/display/VdAppVolume.kt",
            "agent/phone/WifiNetworkOperations.kt",
            "agent/terminal/DetachedTaskSupervisor.kt",
        )

        /** 交互终端会话故意留着 stdin 往 shell 里写命令；收摊由 ShellProcessSupervisor.reapProcess 统一关。 */
        val EXCLUDED_FROM_SCOPE = setOf(
            "agent/terminal/ShellProcessSupervisor.kt",
            /** stdio MCP 服务端同样要一直往子进程 stdin 写 JSON-RPC；收摊由 JavaProcessChild.destroy 先关三条流再 destroy。 */
            "agent/mcp/McpProcessChannel.kt",
            /**
             * 音量看门狗的 stdin 就是「宿主已死」这个信号本身：父端故意不关管道，宿主进程一死内核关掉写端、
             * worker 读到 EOF 才开始恢复；收摊由 worker 自己删状态文件后退出，父端正常退出时 close() 送走它。
             */
            "agent/display/VdAudioWatchdog.kt",
        )
        /** 正确写法只有 `inputStream.use { it.readBytes() }` 这一种，所以直接禁掉裸读。 */
        val BARE_READ = Regex("""(?:inputStream|errorStream)\.readBytes\(\)""")
    }
}
