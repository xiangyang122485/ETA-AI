package io.github.mangi.eta.agent.terminal.linux

import io.github.mangi.eta.core.AgentLogger
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import io.github.mangi.eta.agent.terminal.LinuxDistribution
import io.github.mangi.eta.agent.terminal.TermuxPackages
import io.github.mangi.eta.agent.terminal.AndroidSdkPackages
import io.github.mangi.eta.agent.terminal.extractTermuxDebMember
import io.github.mangi.eta.agent.terminal.extractZipMember

class LinuxApkAnalysisInstallerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun artifactManifestPinsHttpsDownloadsAndIntegrityMetadata() {
        val artifacts = LinuxApkAnalysisInstaller.ARTIFACTS
        val githubArtifacts = artifacts.filterNot { it.id == "aapt2" }
        val aapt2 = artifacts.single { it.id == "aapt2" }

        assertEquals(listOf("jadx", "apktool", "smali", "baksmali", "aapt2"), artifacts.map { it.id })
        assertTrue(githubArtifacts.all { artifact -> artifact.url.startsWith("https://github.com/") })
        assertTrue(githubArtifacts.all { artifact -> artifact.preferredUrls.size == 1 })
        assertTrue(
            githubArtifacts.all { artifact ->
                artifact.preferredUrls.single().startsWith("https://gh-proxy.com/")
            },
        )
        assertEquals(169_857_613L, artifacts.sumOf { artifact -> artifact.sizeBytes })
        assertTrue(LinuxApkAnalysisInstaller.MIN_AVAILABLE_BYTES > artifacts.sumOf { it.sizeBytes } * 2)
    }

    @Test
    fun termuxArtifactsPreferMainlandMirrorsAndPinHashes() {
        val aapt2 = TermuxPackages.AAPT2
        val expectedSuffix = "pool/main/a/aapt2/aapt2_16.0.0.4-4_aarch64.deb"

        assertTrue(aapt2.url.endsWith(expectedSuffix))
        assertEquals(
            listOf(
                "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/$expectedSuffix",
                "https://mirrors.ustc.edu.cn/termux/apt/termux-main/$expectedSuffix",
            ),
            aapt2.preferredUrls,
        )
        assertEquals("1b3e4d716670d78fed4a66e04a1ba92827a36fe3000e9bef98208392f3100050", aapt2.sha256)
        assertEquals(964_248L, aapt2.sizeBytes)
        assertTrue(
            githubArtifacts.all { artifact ->
                artifact.preferredUrls.all { preferred -> preferred.endsWith(artifact.url) }
            },
        )
        assertTrue(aapt2.url.startsWith("https://dl.google.com/dl/android/maven2/com/android/tools/build/aapt2/"))
        assertTrue(aapt2.url.endsWith("-linux_arm64.jar"))
        assertTrue(aapt2.preferredUrls.isEmpty())
        assertTrue(artifacts.all { artifact -> artifact.sha256.matches(Regex("[0-9a-f]{64}")) })
        assertTrue(artifacts.all { artifact -> artifact.sizeBytes > 1_000_000L })
        assertEquals(101_227_257L, artifacts.sumOf { artifact -> artifact.sizeBytes })
        assertTrue(LinuxApkAnalysisInstaller.MIN_AVAILABLE_BYTES > artifacts.sumOf { it.sizeBytes } * 2)
    }

    @Test
    fun cachedArtifactVerificationRejectsWrongSizeAndDigest() {
        val file = temporaryFolder.newFile("artifact.bin")
        val artifact = VerifiedArtifact(
            id = "fixture",
            version = "1",
            fileName = file.name,
            url = "https://example.invalid/artifact.bin",
            sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sizeBytes = 3,
        )
        val downloader = VerifiedArtifactDownloader()

        file.writeText("ab")
        assertFalse(downloader.verify(artifact, file))
        file.writeText("abd")
        assertFalse(downloader.verify(artifact, file))
        file.writeText("abc")
        assertTrue(downloader.verify(artifact, file))
    }

    @Test
    fun apktoolWrapperInjectsArm64Aapt2OnlyForBuildSubcommand() {
        val wrapper = LinuxApkAnalysisInstaller.APKTOOL_WRAPPER
        val aapt2Wrapper = LinuxApkAnalysisInstaller.AAPT2_WRAPPER

        listOf(wrapper, aapt2Wrapper).forEach { script ->
            val syntax = ProcessBuilder("sh", "-n").start()
            syntax.outputStream.use { it.write(script.toByteArray()) }
            assertEquals(0, syntax.waitFor())
        }
        assertFalse(wrapper.contains("APKTOOL_BUILD_UNAVAILABLE"))
        assertTrue(aapt2Wrapper.contains("exec /opt/eta/apk-analysis/current/aapt2/aapt2"))

        val fakeAapt2 = temporaryFolder.newFile("fake-aapt2").apply { setExecutable(true) }
        val fakeBin = temporaryFolder.newFolder("fake-bin")
        File(fakeBin, "java").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\"\n")
            setExecutable(true)
        }
        val testScript = File(temporaryFolder.root, "apktool-test.sh").apply {
            writeText(
                wrapper.replace(
                    "/opt/eta/apk-analysis/current/aapt2/aapt2",
                    fakeAapt2.absolutePath,
                ),
            )
            setExecutable(true)
        }
        fun invoke(vararg args: String): List<String> {
            val process = ProcessBuilder(listOf("sh", testScript.absolutePath) + args).apply {
                environment()["PATH"] = "${fakeBin.absolutePath}:${System.getenv("PATH")}"
            }.start()
            val out = process.inputStream.bufferedReader().readLines()
            assertEquals(0, process.waitFor())
            return out
        }

        assertEquals(
            listOf("-jar", "/opt/eta/apk-analysis/current/lib/apktool.jar", "b", "--aapt", fakeAapt2.absolutePath, "app_dir"),
            invoke("b", "app_dir"),
        )
        assertEquals(
            listOf("-jar", "/opt/eta/apk-analysis/current/lib/apktool.jar", "build", "--aapt", fakeAapt2.absolutePath, "-o", "out.apk", "app_dir"),
            invoke("build", "-o", "out.apk", "app_dir"),
        )
        assertEquals(
            listOf("-jar", "/opt/eta/apk-analysis/current/lib/apktool.jar", "-v", "b", "app_dir", "--aapt", fakeAapt2.absolutePath),
            invoke("-v", "b", "app_dir"),
        )
        assertEquals(
            listOf("-jar", "/opt/eta/apk-analysis/current/lib/apktool.jar", "d", "build"),
            invoke("d", "build"),
        )
        assertEquals(
            listOf("-jar", "/opt/eta/apk-analysis/current/lib/apktool.jar", "b", "-a", "/custom/aapt2", "app_dir"),
            invoke("b", "-a", "/custom/aapt2", "app_dir"),
        )
        assertEquals(
            listOf("-jar", "/opt/eta/apk-analysis/current/lib/apktool.jar", "b", "--help"),
            invoke("b", "--help"),
        )
    }

    @Test
    fun aapt2WrapperLoadsTermuxRuntimeAndFiltersLinkerWarning() {
        val wrapper = LinuxApkAnalysisInstaller.AAPT2_WRAPPER

        assertTrue(wrapper.contains("LD_LIBRARY_PATH=\"${'$'}eta_root/lib\""))
        assertTrue(wrapper.contains("libexec/aapt2"))
        assertTrue(wrapper.contains("grep -v '^WARNING: linker: '"))
        assertTrue(wrapper.contains("[ \"${'$'}{1:-}\" = version ]"))
    }

    @Test
    fun javaWrapperUsesDistributionJavaAlternative() {
        val wrapper = LinuxApkAnalysisInstaller.JAVA_WRAPPER

        assertTrue(wrapper.contains("exec /usr/bin/java"))
    }

    @Test
    fun javaRuntimeUsesSelectedDistributionStablePackage() {
        val alpineCommand = linuxApkJavaInstallCommand(LinuxDistribution.ALPINE)
        val debianCommand = linuxApkJavaInstallCommand(LinuxDistribution.DEBIAN)

        assertTrue(alpineCommand.contains("apk info -e"))
        assertTrue(alpineCommand.contains("'openjdk25-jdk'"))
        assertTrue(alpineCommand.contains("/usr/local/bin/eta-apk"))
        assertTrue(alpineCommand.contains("apk add --no-cache --timeout 30"))
        assertTrue(debianCommand.contains("dpkg-query -W -f='\${Status}'"))
        assertTrue(debianCommand.contains("'openjdk-25-jdk-headless'"))
        assertTrue(debianCommand.contains("/usr/local/bin/eta-apt"))
        assertTrue(debianCommand.contains("-o Acquire::http::Timeout=30"))

        listOf(alpineCommand, debianCommand).forEach { script ->
            val syntax = ProcessBuilder("sh", "-n").start()
            syntax.outputStream.use { it.write(script.toByteArray()) }
            assertEquals(0, syntax.waitFor())
        }
    }

    @Test
    fun termuxDebExtractionKeepsAapt2LibrariesAndSymlinks() {
        val deb = temporaryFolder.newFile("fixture.deb")
        val binaryBytes = "aapt2-binary".encodeToByteArray()
        val libraryBytes = "library-bytes".encodeToByteArray()
        writeDeb(
            deb,
            files = mapOf(
                "./data/data/com.termux/files/usr/bin/aapt2" to binaryBytes,
                "./data/data/com.termux/files/usr/lib/libfixture.so.1.0" to libraryBytes,
                "./data/data/com.termux/files/usr/share/doc/readme.txt" to "ignored".encodeToByteArray(),
            ),
            links = mapOf(
                "./data/data/com.termux/files/usr/lib/libfixture.so" to "libfixture.so.1.0",
            ),
        )
        val libraryDir = temporaryFolder.newFolder("lib")
        val binary = File(temporaryFolder.root, "libexec/aapt2")

        assertTrue(
            extractTermuxDebPackage(
                deb,
                libraryDir,
                binary,
                longArrayOf(1024L * 1024L),
            ),
        )
        assertEquals("aapt2-binary", binary.readText())
        assertEquals("library-bytes", File(libraryDir, "libfixture.so.1.0").readText())
        val link = File(libraryDir, "libfixture.so").toPath()
        if (Files.isSymbolicLink(link)) {
            assertEquals("libfixture.so.1.0", Files.readSymbolicLink(link).toString())
        } else {
            // Windows 无符号链接权限时按目标文件复制，两条路径都必须可用。
            assertEquals("library-bytes", File(libraryDir, "libfixture.so").readText())
        }
        assertNull(libraryDir.listFiles()?.firstOrNull { it.name == "readme.txt" })
    }

    @Test
    fun termuxDebExtractionRefusesPayloadOverBudget() {
        val deb = temporaryFolder.newFile("oversized.deb")
        writeDeb(
            deb,
            files = mapOf(
                "./data/data/com.termux/files/usr/bin/aapt2" to "aapt2-binary".encodeToByteArray(),
                "./data/data/com.termux/files/usr/lib/libfixture.so" to "library-bytes".encodeToByteArray(),
            ),
            links = emptyMap(),
        )
        val libraryDir = temporaryFolder.newFolder("oversized-lib")
        val binary = File(temporaryFolder.root, "oversized-libexec/aapt2")

        assertFalse(
            extractTermuxDebPackage(
                deb,
                libraryDir,
                binary,
                longArrayOf(4L),
            ),
        )
        assertFalse(binary.exists())
    }

    @Test
    fun downloaderUsesPinnedFallbackAfterOfficialEndpointFails() = runBlocking {
        val requestedHosts = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requestedHosts += request.url.host
                if (request.url.host == "official.invalid") {
                    response(request, 502, ByteArray(0))
                } else {
                    response(request, 200, "abc".encodeToByteArray())
                }
            }
            .build()
        val artifact = VerifiedArtifact(
            id = "fixture",
            version = "1",
            fileName = "fixture.bin",
            url = "https://official.invalid/fixture.bin",
            sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sizeBytes = 3,
            fallbackUrls = listOf("https://fallback.invalid/fixture.bin"),
        )
        val target = File(temporaryFolder.root, artifact.fileName)

        assertTrue(VerifiedArtifactDownloader(client, NoopLogger).download(artifact, target))
        assertEquals(listOf("official.invalid", "fallback.invalid"), requestedHosts)
        assertEquals("abc", target.readText())
    }

    @Test
    fun downloaderUsesPreferredMirrorBeforeOfficialEndpoint() = runBlocking {
        val requestedHosts = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requestedHosts += request.url.host
                response(request, 200, "abc".encodeToByteArray())
            }
            .build()
        val artifact = VerifiedArtifact(
            id = "fixture",
            version = "1",
            fileName = "preferred-fixture.bin",
            url = "https://official.invalid/fixture.bin",
            sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sizeBytes = 3,
            preferredUrls = listOf("https://mirror.invalid/fixture.bin"),
        )
        val target = File(temporaryFolder.root, artifact.fileName)

        assertTrue(VerifiedArtifactDownloader(client, NoopLogger).download(artifact, target))
        assertEquals(listOf("mirror.invalid"), requestedHosts)
    }

    @Test
    fun termuxDebMemberExtractionFindsJarBySuffix() {
        val deb = temporaryFolder.newFile("member.deb")
        writeDeb(
            deb,
            files = mapOf(
                "./data/data/com.termux/files/usr/share/java/d8.jar" to "jar-bytes".encodeToByteArray(),
                "./data/data/com.termux/files/usr/share/doc/d8/copyright" to "ignored".encodeToByteArray(),
            ),
            links = emptyMap(),
        )
        val target = File(temporaryFolder.root, "member-lib/d8.jar")

        assertTrue(extractTermuxDebMember(deb, "usr/share/java/d8.jar", target, 1024L))
        assertEquals("jar-bytes", target.readText())

        val missing = File(temporaryFolder.root, "member-lib/apksigner.jar")
        assertFalse(extractTermuxDebMember(deb, "usr/share/java/apksigner.jar", missing, 1024L))
        assertFalse(missing.exists())
    }

    @Test
    fun termuxDebMemberExtractionRefusesOversizedPayload() {
        val deb = temporaryFolder.newFile("member-oversized.deb")
        writeDeb(
            deb,
            files = mapOf(
                "./data/data/com.termux/files/usr/share/java/d8.jar" to "jar-bytes".encodeToByteArray(),
            ),
            links = emptyMap(),
        )
        val target = File(temporaryFolder.root, "member-oversized/d8.jar")

        assertThrows(IOException::class.java) {
            extractTermuxDebMember(deb, "usr/share/java/d8.jar", target, 4L)
        }
        assertFalse(target.exists())
    }

    @Test
    fun zipMemberExtractionTakesOnlyTheNamedEntry() {
        val archive = temporaryFolder.newFile("platform.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("android-37.0/android.jar"))
            zip.write("jar-bytes".encodeToByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("android-37.0/source.properties"))
            zip.write("ignored".encodeToByteArray())
            zip.closeEntry()
        }
        val target = File(temporaryFolder.root, "platform/platform/android.jar")

        assertTrue(extractZipMember(archive, "android-37.0/android.jar", target, 1024L))
        assertEquals("jar-bytes", target.readText())
        val missing = File(temporaryFolder.root, "platform/android-36.jar")
        assertFalse(extractZipMember(archive, "android-36/android.jar", missing, 1024L))
        assertFalse(missing.exists())
    }

    @Test
    fun downloaderSendsApplicationUserAgent() = runBlocking {
        val userAgents = mutableListOf<String?>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                userAgents += chain.request().header("User-Agent")
                response(chain.request(), 200, "abc".encodeToByteArray())
            }
            .build()
        val artifact = VerifiedArtifact(
            id = "fixture",
            version = "1",
            fileName = "user-agent-fixture.bin",
            url = "https://mirror.invalid/user-agent-fixture.bin",
            sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sizeBytes = 3,
        )
        val target = File(temporaryFolder.root, artifact.fileName)

        assertTrue(VerifiedArtifactDownloader(client, NoopLogger).download(artifact, target))
        assertEquals(listOf(VerifiedArtifactDownloader.USER_AGENT), userAgents)
        assertTrue(VerifiedArtifactDownloader.USER_AGENT.startsWith("Eta/"))
    }

    private fun writeDeb(
        file: File,
        files: Map<String, ByteArray>,
        links: Map<String, String>,
    ) {
        val tarBytes = ByteArrayOutputStream()
        TarArchiveOutputStream(tarBytes).use { tar ->
            files.forEach { (name, content) ->
                val entry = TarArchiveEntry(name).apply { size = content.size.toLong() }
                tar.putArchiveEntry(entry)
                tar.write(content)
                tar.closeArchiveEntry()
            }
            links.forEach { (name, linkName) ->
                val entry = TarArchiveEntry(name, TarConstants.LF_SYMLINK)
                entry.linkName = linkName
                tar.putArchiveEntry(entry)
                tar.closeArchiveEntry()
            }
        }
        val xzBytes = ByteArrayOutputStream()
        XZOutputStream(xzBytes, LZMA2Options()).use { xz -> xz.write(tarBytes.toByteArray()) }
        file.outputStream().use { output ->
            ArArchiveOutputStream(output).use { ar ->
                val data = xzBytes.toByteArray()
                ar.putArchiveEntry(ArArchiveEntry("data.tar.xz", data.size.toLong()))
                ar.write(data)
                ar.closeArchiveEntry()
            }
        }
    }

    private fun response(request: Request, code: Int, body: ByteArray): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Failed")
            .body(body.toResponseBody())
            .build()

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
