package io.github.mangi.eta.agent.frida

import io.github.mangi.eta.agent.terminal.LinuxEnvironmentTarget
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 就绪门槛必须对模型可行动：blocking 里点名的每一项，要么是 linux_environment 能安装的 target，
 * 要么是设备属性或开关。JDK 没有独立安装档（随 apk_analysis 档装进环境），只能探命令，
 * 不能按 profile 名判——按名字判的那一版 ready 永远是 false，模型照着说明装 target=jdk 也无处可装。
 */
class FridaEnvironmentGateTest {
    @Test
    fun jdkIsNotAnInstallableTarget() {
        assertNull("jdk 不是可安装的软件档，不许再作为 target 交给模型", LinuxEnvironmentTarget.parse("jdk"))
        assertNotNull("apk_analysis 必须是模型能安装的 target", LinuxEnvironmentTarget.parse("apk_analysis"))
    }

    @Test
    fun readinessProbesJdkCommandsInsteadOfMatchingAProfileId() {
        val source = sourceFile("agent/frida/FridaSessions.kt").readText()
        assertTrue("JDK 就绪必须走 guest 探针", "private fun jdkReady(" in source)
        assertTrue("探针要认环境里真正解析得到的 java/javac/keytool", "command -v keytool" in source)
        assertFalse("不许再按不存在的 jdk 档判就绪", "PROFILE_JDK" in source)
        assertFalse("不许把 jdk 当安装 target 交给模型", "target=jdk" in source)
    }

    @Test
    fun missingComponentsPointAtAnActionableInstallTarget() {
        val source = sourceFile("agent/frida/FridaSessions.kt").readText()
        assertTrue(
            "缺工具档时给出的安装指令必须落在真实 target 上",
            "target=\$PROFILE_APK_ANALYSIS" in source,
        )
    }

    private fun sourceRoot(): File {
        val start = System.getProperty("user.dir") ?: "."
        var base: File? = File(start)
        while (base != null) {
            val candidate = File(base, "src/main/kotlin/io/github/mangi/eta")
            if (File(candidate, "agent/frida/FridaSessions.kt").isFile) return candidate
            val nested = File(base, "app/src/main/kotlin/io/github/mangi/eta")
            if (File(nested, "agent/frida/FridaSessions.kt").isFile) return nested
            base = base.parentFile
        }
        error("找不到 src/main/kotlin（工作目录 $start）")
    }

    private fun sourceFile(relativePath: String): File = File(sourceRoot(), relativePath)
}
