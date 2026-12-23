package io.github.mangi.eta.agent.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安卓原生宿主的命令定位。
 *
 * 这一层只在纯 JVM 上跑：路径是否存在由注入的 `canExecute` 决定，真机上换成 `File.canExecute()`。
 * 因此这几条钉住的是"选哪个目录、找不到时说什么"，不证明安卓能执行任何具体文件——那一条只能上机验。
 */
class McpNativeLaunchTest {
    private val systemOnly = listOf("/system/bin", "/system/xbin", "/vendor/bin")

    @Test
    fun bareCommandUsesTheFirstDirectoryThatHasIt() {
        val resolved = McpNativeLaunch.resolve(
            argv = listOf("toybox", "ls", "-l"),
            searchDirectories = systemOnly,
            canExecute = { it == "/vendor/bin/toybox" },
        )

        assertEquals(listOf("/vendor/bin/toybox", "ls", "-l"), resolved)
    }

    @Test
    fun systemDirectoryOutranksTheBundledOne() {
        val directories = McpNativeLaunch.searchDirectories("/data/app/~~x==/io.github.mangi.eta.dev-X==/lib/arm64")

        val resolved = McpNativeLaunch.resolve(
            argv = listOf("sh"),
            searchDirectories = directories,
            canExecute = { it == "/system/bin/sh" || it.endsWith("/lib/arm64/sh") },
        )

        assertEquals(listOf("/system/bin/sh"), resolved)
        assertEquals("/data/app/~~x==/io.github.mangi.eta.dev-X==/lib/arm64", directories.last())
    }

    /** 随包目录取不到时（上下文还没建好）搜索面只剩系统目录，不会拼出以 null 开头的路径。 */
    @Test
    fun absentNativeLibraryDirLeavesOnlySystemDirectories() {
        assertEquals(systemOnly, McpNativeLaunch.searchDirectories(null))
        assertEquals(systemOnly, McpNativeLaunch.searchDirectories(" "))
    }

    /** 写全路径的命令按原样执行：这一条决定用户能不能指定一个不在搜索目录里的可执行文件。 */
    @Test
    fun commandWithSlashIsExecutedAsWritten() {
        val searched = mutableListOf<String>()
        val resolved = McpNativeLaunch.resolve(
            argv = listOf("/data/local/tmp/eta/mcp-server", "--stdio"),
            searchDirectories = systemOnly,
            canExecute = { searched += it; false },
        )

        assertEquals(listOf("/data/local/tmp/eta/mcp-server", "--stdio"), resolved)
        assertTrue("带斜杠的命令不该再去搜索目录：$searched", searched.isEmpty())
    }

    /** 找不到时要把搜过的目录一并说出去，否则用户无法判断这条命令属于哪个运行环境。 */
    @Test
    fun missingCommandReportsTheCommandAndEveryDirectorySearched() {
        val failure = assertThrows(IllegalStateException::class.java) {
            McpNativeLaunch.resolve(
                argv = listOf("python3", "-m", "demo"),
                searchDirectories = McpNativeLaunch.searchDirectories("/app/lib/arm64"),
                canExecute = { false },
            )
        }

        val message = requireNotNull(failure.message)
        assertTrue(message, "python3" in message)
        listOf("/system/bin", "/system/xbin", "/vendor/bin", "/app/lib/arm64").forEach { directory ->
            assertTrue("$message 应当点名 $directory", directory in message)
        }
        assertTrue(message, "Linux" in message)
    }

    @Test
    fun emptyCommandIsRejectedBeforeSearching() {
        assertThrows(IllegalArgumentException::class.java) {
            McpNativeLaunch.resolve(argv = emptyList(), searchDirectories = systemOnly, canExecute = { true })
        }
    }
}
