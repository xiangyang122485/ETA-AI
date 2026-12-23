package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.testing.assumePosixShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android 构建链不是「装了几个 jar」：自检必须真的走完
 * javac → d8 → aapt2 link → 打包 dex → apksigner 签名/校验 → 读出包名，
 * 任何一段断掉都会在装完那一刻暴露，而不是等用户下一次构建。
 */
class AndroidBuildChainTest {
    private val family = requireNotNull(RuntimeCatalog.family("android"))
    private val version = family.versions.single()

    @Test
    fun catalogPinsTheWholeChain() {
        assertEquals("Android SDK", family.displayName)
        assertEquals("37.0.0", version.version)
        assertEquals(listOf("aapt2", "d8", "apksigner"), version.commands)
        assertEquals(
            listOf(
                "d8", "apksigner",
                "aapt2", "abseil-cpp", "fmt", "libc++", "libexpat", "libpng",
                "libprotobuf", "libzopfli", "zlib",
                "android-platform",
            ),
            version.artifacts.map { it.artifact.id },
        )
        assertEquals(87_710_629L, version.downloadBytes)
        assertTrue(version.installBytes > version.downloadBytes)
        assertEquals(listOf("java", "javac", "jar", "keytool"), version.requiredCommands)
        assertEquals(version.commands.toSet(), version.wrappers.keys)
        assertTrue(version.buildProbe != null)
    }

    @Test
    fun payloadsLandWhereTheWrappersLook() {
        val payloads = version.artifacts.associate { part ->
            part.artifact.id to part.payload
        }

        assertEquals(
            RuntimePayload.DebJar("usr/share/java/d8.jar", "d8.jar"),
            payloads.getValue("d8"),
        )
        assertEquals(
            RuntimePayload.DebJar("usr/share/java/apksigner.jar", "apksigner.jar"),
            payloads.getValue("apksigner"),
        )
        assertEquals(RuntimePayload.TermuxAapt2, payloads.getValue("aapt2"))
        assertEquals(RuntimePayload.TermuxAapt2, payloads.getValue("libprotobuf"))
        assertEquals(
            RuntimePayload.ZipMember("android-37.0/android.jar", "platform/android.jar"),
            payloads.getValue("android-platform"),
        )
    }

    @Test
    fun wrappersResolveTheirOwnVersionDirectory() {
        version.wrappers.forEach { (name, wrapper) ->
            assertTrue("$name 缺少 sh 头", wrapper.startsWith("#!/bin/sh\n"))
            assertTrue("$name 没有按自身位置反解", wrapper.contains("readlink -f \"${'$'}0\""))
            assertFalse("$name 写死了 android 家族路径", "/opt/eta/runtimes/android" in wrapper)
        }

        val d8 = version.wrappers.getValue("d8")
        assertTrue(d8, d8.contains("-cp \"${'$'}eta_root/lib/d8.jar\" com.android.tools.r8.D8"))
        assertFalse("d8.jar 没有 Main-Class，不能用 -jar", "-jar" in d8)
        assertTrue(d8, d8.contains("/opt/eta/runtimes/jdk/current/bin/java"))

        val apksigner = version.wrappers.getValue("apksigner")
        assertTrue(apksigner, apksigner.contains("-jar \"${'$'}eta_root/lib/apksigner.jar\""))

        val aapt2 = version.wrappers.getValue("aapt2")
        assertTrue(aapt2, aapt2.contains("LD_LIBRARY_PATH=\"${'$'}eta_root/lib\""))
        assertTrue(aapt2, aapt2.contains("libexec/aapt2"))
        assertTrue(aapt2, aapt2.contains("grep -v '^WARNING: linker: '"))
    }

    @Test
    fun buildProbeCoversEveryStage() {
        val probe = requireNotNull(version.buildProbe)
        assertEquals(300L, probe.timeoutSeconds)

        listOf(
            "javac --release 11",
            "jar cf",
            "--min-api 26",
            "aapt2\" compile",
            "aapt2\" link",
            "jar uf",
            "keytool -genkeypair",
            "apksigner\" sign",
            "apksigner\" verify",
            "dump badging",
            "package: name='io.github.mangi.eta.buildprobe'",
        ).forEach { step ->
            assertTrue("自检缺少 $step", probe.body.contains(step))
        }
    }

    @Test
    fun stagingProbeBindsTheStagingPaths() {
        val script = runtimeBuildProbeScript(
            binDir = "/opt/eta/runtimes/android/.37.0.0.installing/bin",
            rootDir = "/opt/eta/runtimes/android/.37.0.0.installing",
            body = requireNotNull(version.buildProbe).body,
        )

        assertTrue(script, script.startsWith("set -e\neta_bin='/opt/eta/runtimes/android/.37.0.0.installing/bin'"))
        assertTrue(script, script.contains("eta_root='/opt/eta/runtimes/android/.37.0.0.installing'"))
        assertTrue(script, script.contains("\"\$eta_bin/d8\""))
    }

    @Test
    fun probeAndWrappersAreValidPosixShell() {
        assumePosixShell()
        val scripts = version.wrappers.values + runtimeBuildProbeScript(
            binDir = "/opt/eta/runtimes/android/.37.0.0.installing/bin",
            rootDir = "/opt/eta/runtimes/android/.37.0.0.installing",
            body = requireNotNull(version.buildProbe).body,
        )

        scripts.forEach { script ->
            val process = ProcessBuilder("sh", "-n").start()
            process.outputStream.use { output -> output.write(script.toByteArray()) }
            assertEquals(
                "`sh -n` 拒绝了脚本：${process.errorStream.readBytes().decodeToString()}",
                0,
                process.waitFor(),
            )
        }
    }
}
