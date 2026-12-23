package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 执行身份的两条接缝必须分家：[TerminalRuntime.privilegedIdentity] 交给走 adbd 的一次性命令，
 * [TerminalRuntime.localIdentity] 交给本地 App 进程起的 shell。
 *
 * adb 是 adbd 那条流的身份，本地进程无法以它启动——[ShellProcessSupervisor.startShellProcess]
 * 对这种请求直接 require 拒绝。真机（vivo 测试机）上出现过的失败形状：无线调试执行打开时，
 * 应用内终端（块模式与控制台）每次发送都落到「不支持 adb 身份」这句死路上，共享文件夹页
 * 探测目录时同一条 require 抛在协程里。成因是一个同时被两条链路读取的「默认身份」函数：
 * 它随 adb 一起抬高了，读它的本地进程调用点没有分家。
 *
 * 六格各自独立：只钉一条的话，改坏另一条没人看得见。
 */
class TerminalIdentitySeamGuardTest {

    /** 凡是起本地 shell 的文件，身份只许从进程接缝或显式字面量来。 */
    @Test
    fun processExecutorFilesNeverTakeTheAdbSeam() {
        val offenders = mainSources().filter { (_, code) ->
            val stripped = codeOnly(code)
            PROCESS_EXECUTOR_CALLS.any { it in stripped } && FORBIDDEN_SEAMS.any { it in stripped }
        }
        assertTrue(
            "这些文件起本地进程 shell，却从 adb 优先的接缝取身份，adb 一开就会被 require 拒掉：\n" +
                offenders.joinToString("\n") { (file, _) -> relativeToSourceTree(file) },
            offenders.isEmpty(),
        )
    }

    /** 那个既能给 adbd 又能给本地进程的「默认身份」名字不许再存在。 */
    @Test
    fun ambiguousDefaultIdentityCallIsGone() {
        val hits = mainSources().filter { (_, code) -> AMBIGUOUS_SEAM in codeOnly(code) }
        assertTrue(
            "还有调用点用旧名字取默认身份，这个名字的含义已经分裂（adb 与 root 与 user 三种落点），" +
                "必须写明要哪一条接缝：\n" +
                hits.joinToString("\n") { (file, _) -> relativeToSourceTree(file) },
            hits.isEmpty(),
        )
    }

    /** 进程接缝自己不许改口去读 adb 优先那条，否则这个守卫只剩名字。 */
    @Test
    fun localIdentitySeamCannotReturnAdb() {
        val runtime = codeOnly(source(RUNTIME_FILE))
        val body = functionBody(runtime, "fun localIdentity(", RUNTIME_FILE)
        assertTrue(
            "$RUNTIME_FILE 的 localIdentity 不再只给本地进程能跑的身份：它引用了 adb 优先的接缝",
            ADB_IDENTITY !in body && PRIVILEGED_SEAM !in body,
        )
        assertTrue(
            "$RUNTIME_FILE 的 localIdentity 没有委托身份矩阵：root 已授权时 Android 环境拿不到 su",
            RESOLVE_LOCAL_IDENTITY in body,
        )
        val matrix = functionBody(runtime, "fun resolveLocalIdentity(", RUNTIME_FILE)
        assertTrue(
            "$RUNTIME_FILE 的身份矩阵缺了分档：Linux 后端、root 授权或普通身份三格没写全",
            "LinuxExecutionBackend.PROOT" in matrix &&
                "ExecutionIdentity.ROOT" in matrix &&
                "ExecutionIdentity.USER" in matrix &&
                "rootGranted" in matrix,
        )
    }

    /** 三条 adb 拒绝守卫仍在：真出现 adb 请求时给出可读错误，而不是崩溃。 */
    @Test
    fun adbRefusalsStayDeclared() {
        val user = codeOnly(source(USER_CONTROLLER_FILE))
        val console = codeOnly(source(CONSOLE_CONTROLLER_FILE))
        val supervisor = codeOnly(source(SUPERVISOR_FILE))
        assertTrue("$USER_CONTROLLER_FILE 不再显式拒绝 adb 常驻会话", "ADB_TERMINAL_UNSUPPORTED" in user)
        assertTrue("$CONSOLE_CONTROLLER_FILE 不再显式拒绝 adb 控制台", "ADB_CONSOLE_UNSUPPORTED" in console)
        assertTrue(
            "$SUPERVISOR_FILE 不再硬挡 adb 身份进本地进程执行器：上面两条守卫一旦有人删，" +
                "adb 请求会静默变成一次成功的进程启动",
            SUPERVISOR_REQUIRE.containsMatchIn(supervisor),
        )
    }

    /** 用户侧四个入口按进程接缝取身份，少一个就又是一条死路。 */
    @Test
    fun userFacingSessionEntryPointsUseTheProcessSeam() {
        val missing = USER_FACING_FILES.filter { PROCESS_SEAM_CALL !in codeOnly(source(it)) }
        assertTrue(
            "这些会话入口没从进程接缝取身份（缺 $PROCESS_SEAM_CALL）：\n" + missing.joinToString("\n"),
            missing.isEmpty(),
        )
    }

    /** 身份分档的行为表；不碰进程，离线可跑。 */
    @Test
    fun localIdentityTable() {
        // Android 环境：root 已授权必须走 su，否则安装器 preflight 的 id -u 是 App UID。
        assertEquals(
            ExecutionIdentity.ROOT,
            resolveLocalIdentity(TerminalEnvironment.ANDROID, LinuxExecutionBackend.CHROOT, rootGranted = true),
        )
        assertEquals(
            ExecutionIdentity.USER,
            resolveLocalIdentity(TerminalEnvironment.ANDROID, LinuxExecutionBackend.CHROOT, rootGranted = false),
        )
        // Linux 环境只看后端，与 root 探测结果无关。
        assertEquals(
            ExecutionIdentity.ROOT,
            resolveLocalIdentity(TerminalEnvironment.ALPINE, LinuxExecutionBackend.CHROOT, rootGranted = false),
        )
        assertEquals(
            ExecutionIdentity.USER,
            resolveLocalIdentity(TerminalEnvironment.DEBIAN, LinuxExecutionBackend.PROOT, rootGranted = true),
        )
        // 测试进程里 RootAccess 未授权：本地接缝不得在无授权时自行提权。
        assertEquals(ExecutionIdentity.USER, TerminalRuntime.localIdentity(TerminalEnvironment.ANDROID))
        assertEquals(
            ExecutionIdentity.USER,
            TerminalRuntime.localIdentity(
                TerminalEnvironment.DEBIAN,
                "/data/user/0/x/files/terminal-user/proot/debian/rootfs",
            ),
        )
        assertEquals(ExecutionIdentity.ROOT, TerminalRuntime.localIdentity(TerminalEnvironment.ALPINE, null))
    }

    private fun mainSources(): List<Pair<File, String>> =
        sourceRoot().walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .map { it to it.readText() }
            .toList()

    private fun relativeToSourceTree(file: File): String =
        file.invariantSeparatorsPath.removePrefix(sourceRoot().invariantSeparatorsPath + "/")

    private fun source(relativePath: String): String {
        val file = File(sourceRoot(), relativePath)
        assertTrue("找不到 $relativePath，这条守卫等于没跑", file.isFile)
        return file.readText()
    }

    /** 注释里出现的名字不算实现真的做了这件事。 */
    private fun codeOnly(text: String): String =
        text.lines().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) "" else line
        }

    /** 取一个函数从签名到下一个函数声明之间的正文（object 里的成员带缩进）。 */
    private fun functionBody(text: String, signature: String, fileName: String): String {
        val start = text.indexOf(signature)
        assertTrue("$fileName 里没有 $signature：这条守卫钉的目标不存在", start >= 0)
        val rest = text.substring(start + signature.length)
        val end = Regex("^\\s*fun ", RegexOption.MULTILINE).find(rest)?.range?.first ?: rest.length
        return rest.substring(0, end)
    }

    private fun sourceRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, MAIN_ROOT).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, MAIN_ROOT) }
        assertTrue("找不到 $MAIN_ROOT，这条守卫等于没跑", root != null && root.isDirectory)
        return root!!
    }

    private companion object {
        const val MAIN_ROOT = "app/src/main/kotlin/io/github/mangi/eta"
        const val RUNTIME_FILE = "agent/terminal/TerminalRuntime.kt"
        const val USER_CONTROLLER_FILE = "agent/terminal/UserTerminalController.kt"
        const val CONSOLE_CONTROLLER_FILE = "agent/terminal/ConsoleSessionController.kt"
        const val SUPERVISOR_FILE = "agent/terminal/ShellProcessSupervisor.kt"

        const val PROCESS_SEAM_CALL = "TerminalRuntime.localIdentity("
        const val AMBIGUOUS_SEAM = "TerminalRuntime.defaultIdentity"
        const val ADB_IDENTITY = "ExecutionIdentity.ADB"
        const val RESOLVE_LOCAL_IDENTITY = "resolveLocalIdentity("

        /** object 内部调用不带前缀，钉住裸名才两种写法都拦住。 */
        const val PRIVILEGED_SEAM = "privilegedIdentity("

        val FORBIDDEN_SEAMS = listOf("TerminalRuntime.privilegedIdentity(", AMBIGUOUS_SEAM)

        val PROCESS_EXECUTOR_CALLS = listOf("startShellProcess(", "runOneShotShell(")

        val USER_FACING_FILES = listOf(
            USER_CONTROLLER_FILE,
            CONSOLE_CONTROLLER_FILE,
            "ui/state/UserTerminalStore.kt",
            "ui/state/ConsoleStore.kt",
        )

        val SUPERVISOR_REQUIRE = Regex("require\\(identity != ExecutionIdentity\\.ADB\\)")
    }
}
