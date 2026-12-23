package io.github.mangi.eta.agent.mcp

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置 JADX 反编译 MCP 的契约守卫：
 * 1. JAR 不打进 APK，而是按需下载并固定校验体积和 SHA-256；
 * 2. 播种接线必须是 stdio 传输 + Linux 宿主 + guest 内的 JAR 路径；
 * 3. 逆向技能正文保留 MCP 说明，模型才知道有这组结构化工具可用。
 */
class BuiltinJadxMcpGuardTest {
    @Test
    fun jadxJarUsesPinnedOnDemandDownloadContract() {
        val source = File(projectRoot(), SEEDER_RELATIVE).readText()
        assertTrue("JADX JAR 必须有固定 SHA-256", "JAR_SHA256" in source)
        assertTrue("JADX JAR 必须有固定体积", "JAR_BYTES" in source)
        assertTrue("JADX JAR 必须按需下载", "ensureJar" in source && "download(" in source)
        assertTrue("下载完成后必须校验固定体积和指纹", "temp.length() != JAR_BYTES" in source && "sha256(temp) != JAR_SHA256" in source)
    }

    @Test
    fun seederWiresStdioLinuxGuestJar() {
        val source = File(projectRoot(), SEEDER_RELATIVE).readText()
        assertTrue("播种器源码一条都没读到，这条守卫等于没跑", source.isNotBlank())
        assertTrue("播种器没有用 stdio 传输", "McpTransportKind.STDIO" in source)
        assertTrue("播种器没有用 Linux 宿主，Java 运行时只在 guest", "McpProcessHost.LINUX" in source)
        assertFalse("播种器把宿主设成了原生档，原生侧没有 JVM", "McpProcessHost.NATIVE" in source)
        assertTrue("命令行没有指向 guest 内的 JAR 路径", GUEST_JAR_PATH in source)
        assertTrue("命令行没有显式声明 stdio 传输", "--transport stdio" in source)
    }

    @Test
    fun reverseSkillKeepsMcpNote() {
        val skill = File(assetsRoot(), "builtin_skills/reverse-engineer-anything/SKILL.md").readText()
        assertTrue("逆向技能正文一条都没读到，这条守卫等于没跑", skill.isNotBlank())
        assertTrue("逆向技能没有提到反编译 MCP 服务", "MCP" in skill)
        assertTrue("逆向技能没有给出加载 APK 的工具名", "load_apk" in skill)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun assetsRoot(): File = File(projectRoot(), "app/src/main/assets")

    private fun projectRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "app/src/main/assets").isDirectory) {
            dir = dir.parentFile
        }
        return dir ?: error("定位不到 app/src/main/assets，这条守卫等于没跑")
    }

    private companion object {
        const val JAR_RELATIVE = "mcp/jadx-headless-mcp-0.7.1-all.jar"
        const val JAR_SHA256 = "6e5eacf500b64292bfb73c49797c1958f6ee44646e43e868039ae7feb573ff75"
        const val JAR_BYTES = 42_619_858L
        const val GUEST_JAR_PATH = "/opt/eta/mcp/jadx-headless-mcp-0.7.1-all.jar"
        const val SEEDER_RELATIVE = "app/src/main/kotlin/io/github/mangi/eta/agent/mcp/BuiltinJadxMcp.kt"
    }
}