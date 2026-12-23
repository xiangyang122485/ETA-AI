package io.github.mangi.eta.agent.terminal.linux

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import io.github.mangi.eta.agent.terminal.LinuxDistribution
import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.agent.terminal.AndroidSdkPackages
import io.github.mangi.eta.agent.terminal.RuntimeInstallResult
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import io.github.mangi.eta.agent.terminal.TermuxPackages
import io.github.mangi.eta.agent.terminal.RuntimeInstaller
import io.github.mangi.eta.agent.terminal.terminalEnvironment

internal enum class ApkAnalysisInstallStage {
    CHECKING,
    DOWNLOADING,
    PREPARING,
    INSTALLING_JAVA,
    ACTIVATING,
    VERIFYING,
    COMPLETE,
}

internal data class ApkAnalysisInstallProgress(
    val stage: ApkAnalysisInstallStage,
    val artifactName: String? = null,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
)

internal sealed interface ApkAnalysisInstallResult {
    data object AlreadyReady : ApkAnalysisInstallResult
    data object EnvironmentNotReady : ApkAnalysisInstallResult
    data class InsufficientSpace(val requiredBytes: Long, val availableBytes: Long) : ApkAnalysisInstallResult
    data object Installed : ApkAnalysisInstallResult
    data class Failed(val stage: ApkAnalysisInstallStage) : ApkAnalysisInstallResult
}

internal fun linuxApkAnalysisReady(rootfs: File): Boolean {
    val marker = File(rootfs, AlpineEnvironmentPaths.APK_ANALYSIS_MARKER)
    if (!marker.isFile) return false
    return marker.useLines { lines ->
        lines.any { line -> line.trim() == "profile=${AlpineEnvironmentPaths.APK_ANALYSIS_REVISION}" }
    }
}

internal fun linuxApkJavaInstallCommand(distribution: LinuxDistribution): String =
    when (distribution) {
        LinuxDistribution.ALPINE -> "/usr/local/bin/eta-apk install openjdk25-jdk"
        LinuxDistribution.DEBIAN -> "/usr/local/bin/eta-apt install openjdk-25-jdk-headless"
    }

internal fun isSafeLibraryName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '\u0000' !in name && '/' !in name

/** Termux deb 是 ar 容器，payload 为 data.tar.xz；只取 aapt2 与 usr/lib 下的运行库。 */
internal fun extractTermuxDebPackage(
    archive: File,
    libraryDir: File,
    binaryTarget: File,
    remainingBytes: LongArray,
): Boolean {
    val links = mutableListOf<Pair<File, String>>()
    var dataMemberFound = false
    var extractedAny = false
    archive.inputStream().buffered().use { raw ->
        ArArchiveInputStream(raw).use { ar ->
            while (true) {
                val member = ar.nextEntry ?: break
                if (member.name.trimEnd('/') != "data.tar.xz") continue
                dataMemberFound = true
                TarArchiveInputStream(XZInputStream(ar, 64 * 1024)).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        val name = entry.name
                        val baseName = name.substringAfterLast('/')
                        when {
                            entry.isSymbolicLink -> {
                                if ("/usr/lib/" in name && isSafeLibraryName(baseName)) {
                                    links += File(libraryDir, baseName) to entry.linkName.substringAfterLast('/')
                                }
                            }
                            entry.isFile && name.endsWith("/usr/bin/aapt2") -> {
                                extractedAny =
                                    copyArchiveEntry(tar, entry.size, binaryTarget, remainingBytes) || extractedAny
                            }
                            entry.isFile && "/usr/lib/" in name && ".so" in baseName &&
                                isSafeLibraryName(baseName) -> {
                                extractedAny =
                                    copyArchiveEntry(tar, entry.size, File(libraryDir, baseName), remainingBytes) ||
                                        extractedAny
                            }
                        }
                    }
                }
                break
            }
        }
    }
    if (!dataMemberFound || !extractedAny) return false
    for ((target, linkName) in links) {
        try {
            Files.deleteIfExists(target.toPath())
            Files.createSymbolicLink(target.toPath(), Paths.get(linkName))
        } catch (_: IOException) {
            val source = File(target.parentFile, linkName)
            if (!source.isFile) return false
            source.copyTo(target, overwrite = true)
        }
    }
    return true
}

private fun copyArchiveEntry(
    tar: TarArchiveInputStream,
    size: Long,
    target: File,
    remainingBytes: LongArray,
): Boolean {
    if (size <= 0 || size > remainingBytes[0]) return false
    remainingBytes[0] -= size
    target.parentFile?.mkdirs()
    target.outputStream().buffered().use { output ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = size
        while (remaining > 0) {
            val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) return false
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
    return true
}

/** 为当前 Linux 发行版安装 Java 分析工具与 arm64 aapt2，支持解码、检查与回编译。 */
internal class LinuxApkAnalysisInstaller(
    private val context: Context,
    private val distribution: LinuxDistribution,
    private val artifactDownloader: VerifiedArtifactDownloader = VerifiedArtifactDownloader(),
) {
    private val rootfs = LinuxEnvironmentPaths.rootfsDir(context, distribution)

    fun isReady(): Boolean = linuxApkAnalysisReady(rootfs)

    suspend fun install(
        onProgress: suspend (ApkAnalysisInstallProgress) -> Unit = {},
    ): ApkAnalysisInstallResult {
        installMutex.lock()
        return try {
            installLocked(onProgress)
        } finally {
            installMutex.unlock()
        }
    }

    private suspend fun installLocked(
        onProgress: suspend (ApkAnalysisInstallProgress) -> Unit,
    ): ApkAnalysisInstallResult = withContext(Dispatchers.IO) {
        if (isReady()) return@withContext ApkAnalysisInstallResult.AlreadyReady
        onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.CHECKING))
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath) ||
            !File(rootfs, AlpineEnvironmentPaths.COMMON_TOOLS_MARKER).isFile
        ) {
            return@withContext ApkAnalysisInstallResult.EnvironmentNotReady
        }
        val availableBytes = rootfs.parentFile?.usableSpace ?: context.filesDir.usableSpace
        if (availableBytes < MIN_AVAILABLE_BYTES) {
            return@withContext ApkAnalysisInstallResult.InsufficientSpace(
                requiredBytes = MIN_AVAILABLE_BYTES,
                availableBytes = availableBytes,
            )
        }

        val downloadedArtifacts = linkedMapOf<VerifiedArtifact, File>()
        for (artifact in ARTIFACTS) {
            coroutineContext.ensureActive()
            val target = File(AlpineEnvironmentPaths.artifactDir(context), artifact.fileName)
            onProgress(
                ApkAnalysisInstallProgress(
                    stage = ApkAnalysisInstallStage.DOWNLOADING,
                    artifactName = artifact.id,
                    totalBytes = artifact.sizeBytes,
                ),
            )
            val downloaded = artifactDownloader.download(artifact, target) { downloadedBytes, totalBytes ->
                onProgress(
                    ApkAnalysisInstallProgress(
                        stage = ApkAnalysisInstallStage.DOWNLOADING,
                        artifactName = artifact.id,
                        downloadedBytes = downloadedBytes,
                        totalBytes = totalBytes,
                    ),
                )
            }
            if (!downloaded) {
                return@withContext ApkAnalysisInstallResult.Failed(ApkAnalysisInstallStage.DOWNLOADING)
            }
            downloadedArtifacts[artifact] = target
        }

        coroutineContext.ensureActive()
        onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.PREPARING))
        val staging = AlpineEnvironmentPaths.profileStagingDir(context, PROFILE_ID)
        if (!prepareStaging(staging, downloadedArtifacts)) {
            return@withContext ApkAnalysisInstallResult.Failed(ApkAnalysisInstallStage.PREPARING)
        }

        coroutineContext.ensureActive()
        onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.INSTALLING_JAVA))
        if (!installJava(rootfs)) {
            return@withContext ApkAnalysisInstallResult.Failed(ApkAnalysisInstallStage.INSTALLING_JAVA)
        }

        coroutineContext.ensureActive()
        onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.ACTIVATING))
        if (!activateStaging(rootfs, staging)) {
            return@withContext ApkAnalysisInstallResult.Failed(ApkAnalysisInstallStage.ACTIVATING)
        }

        coroutineContext.ensureActive()
        onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.VERIFYING))
        if (!verifyAndMark(rootfs)) {
            rollback(rootfs)
            return@withContext ApkAnalysisInstallResult.Failed(ApkAnalysisInstallStage.VERIFYING)
        }

        cleanupAfterSuccess(rootfs, downloadedArtifacts.values)
        onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.COMPLETE))
        ApkAnalysisInstallResult.Installed
    }

    private fun prepareStaging(
        staging: File,
        artifacts: Map<VerifiedArtifact, File>,
    ): Boolean = try {
        staging.deleteRecursively()
        check(staging.mkdirs())
        val jadxArchive = artifacts.getValue(JADX_ARTIFACT)
        check(extractJadx(jadxArchive, staging))
        val libraryDir = File(staging, "lib").apply { check(mkdirs()) }
        artifacts.getValue(APKTOOL_ARTIFACT).copyTo(File(libraryDir, "apktool.jar"), overwrite = true)
        artifacts.getValue(SMALI_ARTIFACT).copyTo(File(libraryDir, "smali.jar"), overwrite = true)
        artifacts.getValue(BAKSMALI_ARTIFACT).copyTo(File(libraryDir, "baksmali.jar"), overwrite = true)
        val frameworkDir = File(staging, "framework").apply { check(mkdirs()) }
        check(extractPlatformJar(artifacts.getValue(AndroidSdkPackages.PLATFORM_37), File(frameworkDir, "1.apk")))
        val execDir = File(staging, "libexec").apply { check(mkdirs()) }
        val aapt2 = File(execDir, "aapt2")
        val remainingBytes = longArrayOf(MAX_TERMUX_EXTRACTED_BYTES)
        for (artifact in TermuxPackages.AAPT2_WITH_LIBRARIES) {
            check(extractTermuxDebPackage(artifacts.getValue(artifact), libraryDir, aapt2, remainingBytes))
        }
        check(aapt2.isFile && aapt2.length() > 0L && aapt2.setExecutable(true, false))
        val binDir = File(staging, "bin").apply { check(mkdirs()) }
        File(binDir, "java").writeText(JAVA_WRAPPER)
        File(binDir, "aapt2").writeText(AAPT2_WRAPPER)
        File(binDir, "apktool").writeText(APKTOOL_WRAPPER)
        File(binDir, "smali").writeText(javaJarWrapper("smali.jar"))
        File(binDir, "baksmali").writeText(javaJarWrapper("baksmali.jar"))
        true
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        AndroidAgentLogger.warn(
            "APK analysis profile action=prepare outcome=failed errorType=${throwable.safeLogType()}",
        )
        staging.deleteRecursively()
        false
    }

    private fun extractJadx(archive: File, staging: File): Boolean {
        val targets = mapOf(
            "bin/jadx" to File(staging, "jadx/bin/jadx"),
            "lib/jadx-$JADX_VERSION-all.jar" to File(staging, "jadx/lib/jadx-$JADX_VERSION-all.jar"),
            "LICENSE" to File(staging, "licenses/jadx-LICENSE"),
        )
        val extracted = mutableSetOf<String>()
        var extractedBytes = 0L
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = targets[entry.name]
                if (target != null) {
                    check(!entry.isDirectory && extracted.add(entry.name))
                    target.parentFile?.mkdirs()
                    target.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            extractedBytes += count.toLong()
                            check(extractedBytes <= MAX_JADX_EXTRACTED_BYTES)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        return extracted == targets.keys
    }

    private fun extractPlatformJar(archive: File, target: File): Boolean {
        val entryName = "${AndroidSdkPackages.PLATFORM_DIR}/android.jar"
        var extractedBytes = 0L
        target.parentFile?.mkdirs()
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return false
                if (entry.name == entryName && !entry.isDirectory) {
                    target.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            extractedBytes += count.toLong()
                            check(extractedBytes <= MAX_PLATFORM_JAR_BYTES)
                            output.write(buffer, 0, count)
                        }
                    }
                    return extractedBytes > 0
                }
                zip.closeEntry()
            }
        }
    }

    private suspend fun installJava(rootfs: File): Boolean {
        val result = InstallerShellRunner.run(
            command = linuxApkJavaInstallCommand(distribution),
            timeoutSeconds = 900,
            environment = distribution.terminalEnvironment,
            linuxRootfsPath = rootfs.absolutePath,
        )
        AndroidAgentLogger.info(
            "APK analysis profile action=install_java " +
                "outcome=${if (result.exitCode == 0) "succeeded" else "failed"} " +
                "exitCode=${result.exitCode} outputChars=${result.output.length}",
        )
        if (result.exitCode == 0) return true
        // 发行版仓库不一定带 openjdk-25（Debian trixie 主线只有 21），退回市场里钉死的 Temurin 25，
        // 它会把自己链接到 /usr/local/bin/java，验证脚本按 PATH 找得到。
        val pinned = RuntimeCatalog.version(JDK_RUNTIME_FAMILY, JDK_RUNTIME_VERSION) ?: return false
        val fallback = RuntimeInstaller(context, distribution).install(pinned)
        AndroidAgentLogger.info(
            "APK analysis profile action=install_java source=runtime_market " +
                "outcome=${fallback::class.simpleName}",
        )
        if (fallback !is RuntimeInstallResult.Installed && fallback !is RuntimeInstallResult.AlreadyInstalled) {
            return false
        }
        // wrapper 固定 exec /usr/bin/java，而市场 JDK 落在 /usr/local/bin，补一个发行版惯用的入口。
        val link = InstallerShellRunner.run(
            command = "ln -sf /opt/eta/runtimes/jdk/current/bin/java /usr/bin/java",
            timeoutSeconds = 60,
            environment = distribution.terminalEnvironment,
            linuxRootfsPath = rootfs.absolutePath,
        )
        return link.exitCode == 0
    }

    private suspend fun activateStaging(rootfs: File, staging: File): Boolean {
        if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) == LinuxExecutionBackend.PROOT) {
            return activateRootless(rootfs, staging)
        }
        val profileRoot = File(rootfs, "opt/eta/apk-analysis")
        val current = File(profileRoot, "current")
        val installing = File(profileRoot, "current.installing")
        val previous = File(profileRoot, "previous")
        val command = """
            ${AndroidBusyBox.discoveryScript()}
            [ -n "${'$'}eta_busybox" ] || exit 127
            "${'$'}eta_busybox" mkdir -p ${shellQuote(profileRoot.absolutePath)} || exit 70
            "${'$'}eta_busybox" rm -rf ${shellQuote(installing.absolutePath)} ${shellQuote(previous.absolutePath)}
            "${'$'}eta_busybox" mv ${shellQuote(staging.absolutePath)} ${shellQuote(installing.absolutePath)} || exit 71
            "${'$'}eta_busybox" chmod 0755 \
              ${shellQuote(File(installing, "jadx/bin/jadx").absolutePath)} \
              ${shellQuote(File(installing, "bin/java").absolutePath)} \
              ${shellQuote(File(installing, "bin/apktool").absolutePath)} \
              ${shellQuote(File(installing, "bin/aapt2").absolutePath)} \
              ${shellQuote(File(installing, "libexec/aapt2").absolutePath)} \
              ${shellQuote(File(installing, "bin/smali").absolutePath)} \
              ${shellQuote(File(installing, "bin/baksmali").absolutePath)} || exit 72
            eta_link_commands() {
              "${'$'}eta_busybox" mkdir -p ${shellQuote(File(rootfs, "usr/local/bin").absolutePath)} || return 1
              for eta_command in java jadx apktool aapt2 smali baksmali; do
                "${'$'}eta_busybox" rm -f ${shellQuote(File(rootfs, "usr/local/bin").absolutePath)}/"${'$'}eta_command"
              done
              "${'$'}eta_busybox" ln -s ../../../opt/eta/apk-analysis/current/bin/java \
                ${shellQuote(File(rootfs, "usr/local/bin/java").absolutePath)} || return 1
              "${'$'}eta_busybox" ln -s ../../../opt/eta/apk-analysis/current/jadx/bin/jadx \
                ${shellQuote(File(rootfs, "usr/local/bin/jadx").absolutePath)} || return 1
              for eta_command in apktool aapt2 smali baksmali; do
                "${'$'}eta_busybox" ln -s ../../../opt/eta/apk-analysis/current/bin/"${'$'}eta_command" \
                  ${shellQuote(File(rootfs, "usr/local/bin").absolutePath)}/"${'$'}eta_command" || return 1
              done
            }
            eta_restore_previous() {
              "${'$'}eta_busybox" rm -rf ${shellQuote(current.absolutePath)}
              if [ -d ${shellQuote(previous.absolutePath)} ]; then
                "${'$'}eta_busybox" mv ${shellQuote(previous.absolutePath)} ${shellQuote(current.absolutePath)}
                eta_link_commands || true
              fi
            }
            if [ -d ${shellQuote(current.absolutePath)} ]; then
              "${'$'}eta_busybox" mv ${shellQuote(current.absolutePath)} ${shellQuote(previous.absolutePath)} || exit 73
            fi
            "${'$'}eta_busybox" mv ${shellQuote(installing.absolutePath)} ${shellQuote(current.absolutePath)} || {
              eta_restore_previous
              exit 74
            }
            eta_link_commands || {
              eta_restore_previous
              exit 76
            }
            "${'$'}eta_busybox" rm -f ${shellQuote(File(rootfs, AlpineEnvironmentPaths.APK_ANALYSIS_MARKER).absolutePath)}
        """.trimIndent()
        val result = InstallerShellRunner.run(
            command = command,
            timeoutSeconds = 60,
            environment = TerminalEnvironment.ANDROID,
        )
        AndroidAgentLogger.info(
            "APK analysis profile action=activate " +
                "outcome=${if (result.exitCode == 0) "succeeded" else "failed"} exitCode=${result.exitCode}",
        )
        return result.exitCode == 0
    }

    private suspend fun verifyAndMark(rootfs: File): Boolean {
        val command = """
            rm -f /${AlpineEnvironmentPaths.APK_ANALYSIS_MARKER}
            java -version >/dev/null 2>&1 || exit 81
            jadx --version >/dev/null 2>&1 || exit 82
            apktool --version >/dev/null 2>&1 || exit 83
            smali --version >/dev/null 2>&1 || exit 84
            baksmali --version >/dev/null 2>&1 || exit 85
            aapt2 version >/dev/null 2>&1 || exit 87
            eta_check=/tmp/.eta-apk-rebuild-check
            rm -rf "${'$'}eta_check"
            mkdir -p "${'$'}eta_check/res/values" || exit 88
            cat > "${'$'}eta_check/AndroidManifest.xml" <<'ETA_CHECK_EOF'
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="io.github.mangi.eta.apkcheck" android:versionCode="1" android:versionName="1.0">
              <uses-sdk android:minSdkVersion="33" android:targetSdkVersion="37"/>
              <application android:hasCode="false"/>
            </manifest>
            ETA_CHECK_EOF
            cat > "${'$'}eta_check/res/values/values.xml" <<'ETA_CHECK_EOF'
            <resources><string name="eta_check">Eta check</string></resources>
            ETA_CHECK_EOF
            aapt2 compile --dir "${'$'}eta_check/res" -o "${'$'}eta_check/compiled.zip" || exit 89
            aapt2 link -o "${'$'}eta_check/check.apk" \
              -I /opt/eta/apk-analysis/current/framework/1.apk \
              --manifest "${'$'}eta_check/AndroidManifest.xml" \
              "${'$'}eta_check/compiled.zip" || exit 89
            apktool d -f "${'$'}eta_check/check.apk" -o "${'$'}eta_check/decoded" >/dev/null 2>&1 || exit 90
            apktool b -f "${'$'}eta_check/decoded" -o "${'$'}eta_check/rebuilt.apk" >/dev/null 2>&1 || exit 91
            aapt2 dump badging "${'$'}eta_check/rebuilt.apk" 2>/dev/null | grep -q "package: name='io.github.mangi.eta.apkcheck'" || exit 92
            rm -rf "${'$'}eta_check"
            cat > /${AlpineEnvironmentPaths.APK_ANALYSIS_MARKER} <<'ETA_APK_ANALYSIS_EOF'
            profile=${AlpineEnvironmentPaths.APK_ANALYSIS_REVISION}
            jadx=$JADX_VERSION
            apktool=$APKTOOL_VERSION
            aapt2=$AAPT2_VERSION
            platform=android-${AndroidSdkPackages.PLATFORM_API}
            smali=$SMALI_VERSION
            ETA_APK_ANALYSIS_EOF
            chmod 0644 /${AlpineEnvironmentPaths.APK_ANALYSIS_MARKER} || exit 86
        """.trimIndent()
        val result = InstallerShellRunner.run(
            command = command,
            timeoutSeconds = 180,
            environment = distribution.terminalEnvironment,
            linuxRootfsPath = rootfs.absolutePath,
        )
        val outputTail = result.output.takeLast(VERIFY_OUTPUT_TAIL_CHARS).replace('\n', ' ').trim()
        AndroidAgentLogger.info(
            "APK analysis profile action=verify " +
                "outcome=${if (result.exitCode == 0) "succeeded" else "failed"} " +
                "exitCode=${result.exitCode} outputChars=${result.output.length}" +
                if (result.exitCode == 0) "" else " outputTail=$outputTail",
        )
        return result.exitCode == 0
    }

    private suspend fun rollback(rootfs: File) {
        val profileRoot = File(rootfs, "opt/eta/apk-analysis")
        val current = File(profileRoot, "current")
        val previous = File(profileRoot, "previous")
        if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) == LinuxExecutionBackend.PROOT) {
            current.deleteRecursively()
            File(rootfs, AlpineEnvironmentPaths.APK_ANALYSIS_MARKER).delete()
            if (previous.exists()) previous.renameTo(current)
            return
        }
        val command = """
            ${AndroidBusyBox.discoveryScript()}
            [ -n "${'$'}eta_busybox" ] || exit 127
            "${'$'}eta_busybox" rm -rf ${shellQuote(current.absolutePath)}
            "${'$'}eta_busybox" rm -f ${shellQuote(File(rootfs, AlpineEnvironmentPaths.APK_ANALYSIS_MARKER).absolutePath)}
            if [ -d ${shellQuote(previous.absolutePath)} ]; then
              "${'$'}eta_busybox" mv ${shellQuote(previous.absolutePath)} ${shellQuote(current.absolutePath)}
            fi
        """.trimIndent()
        InstallerShellRunner.run(command, 30, TerminalEnvironment.ANDROID)
    }

    private suspend fun cleanupAfterSuccess(rootfs: File, artifacts: Collection<File>) {
        artifacts.forEach(File::delete)
        val previous = File(rootfs, "opt/eta/apk-analysis/previous")
        if (LinuxEnvironmentPaths.backendOf(rootfs.absolutePath) == LinuxExecutionBackend.PROOT) {
            previous.deleteRecursively()
            return
        }
        val command = """
            ${AndroidBusyBox.discoveryScript()}
            [ -n "${'$'}eta_busybox" ] || exit 127
            "${'$'}eta_busybox" rm -rf ${shellQuote(previous.absolutePath)}
        """.trimIndent()
        InstallerShellRunner.run(command, 30, TerminalEnvironment.ANDROID)
    }

    private fun activateRootless(rootfs: File, staging: File): Boolean {
        val profileRoot = File(rootfs, "opt/eta/apk-analysis").apply { mkdirs() }
        val current = File(profileRoot, "current")
        val previous = File(profileRoot, "previous")
        if (previous.exists() && !previous.deleteRecursively()) return false
        if (current.exists() && !current.renameTo(previous)) return false
        try {
            if (!staging.renameTo(current)) throw java.io.IOException("无法激活工具目录")
            listOf(
                "jadx/bin/jadx",
                "bin/java",
                "bin/apktool",
                "bin/aapt2",
                "libexec/aapt2",
                "bin/smali",
                "bin/baksmali",
            ).forEach {
                if (!File(current, it).setExecutable(true, false)) throw java.io.IOException("无法设置工具权限")
            }
            val localBin = File(rootfs, "usr/local/bin").apply { mkdirs() }
            listOf("java", "jadx", "apktool", "aapt2", "smali", "baksmali").forEach { name ->
                val path = File(localBin, name).toPath()
                java.nio.file.Files.deleteIfExists(path)
                val relative = if (name == "jadx") "jadx/bin/jadx" else "bin/$name"
                java.nio.file.Files.createSymbolicLink(path, java.nio.file.Paths.get("../../../opt/eta/apk-analysis/current/$relative"))
            }
            File(rootfs, AlpineEnvironmentPaths.APK_ANALYSIS_MARKER).delete()
            return true
        } catch (_: java.io.IOException) {
            current.deleteRecursively()
            if (previous.exists()) previous.renameTo(current)
            return false
        }
    }

    companion object {
        private const val PROFILE_ID = "apk-analysis"
        private const val VERIFY_OUTPUT_TAIL_CHARS = 600
        private const val JADX_VERSION = "1.5.6"
        private const val APKTOOL_VERSION = "3.0.3"
        private const val SMALI_VERSION = "3.0.10"
        internal const val AAPT2_VERSION = "2.20-android-16.0.0_r4"
        private const val MAX_JADX_EXTRACTED_BYTES = 128L * 1024L * 1024L
        private const val JDK_RUNTIME_FAMILY = "jdk"
        private const val JDK_RUNTIME_VERSION = "25.0.5+8"
        private const val MAX_PLATFORM_JAR_BYTES = 64L * 1024L * 1024L
        private const val MAX_TERMUX_EXTRACTED_BYTES = 64L * 1024L * 1024L
        internal const val MIN_AVAILABLE_BYTES = 768L * 1024L * 1024L

        private val installMutex = Mutex()
        private val GITHUB_PROXY_PREFIXES = listOf(
            "https://gh-proxy.com/",
        )

        internal val JADX_ARTIFACT = githubReleaseArtifact(
            id = "jadx",
            version = JADX_VERSION,
            fileName = "jadx-$JADX_VERSION.zip",
            repository = "skylot/jadx",
            tag = "v$JADX_VERSION",
            sha256 = "545ea2be9c242511bc145755cf4bda2485ade42966e096f8b4d3da2a230e8974",
            sizeBytes = 72_646_741L,
        )
        internal val APKTOOL_ARTIFACT = githubReleaseArtifact(
            id = "apktool",
            version = APKTOOL_VERSION,
            fileName = "apktool_$APKTOOL_VERSION.jar",
            repository = "iBotPeaches/Apktool",
            tag = "v$APKTOOL_VERSION",
            sha256 = "dbf930b076c6b9be08d57c449cacefc3bdd6b71ebd59b3066fc0e1f5b14f9423",
            sizeBytes = 15_478_013L,
        )
        internal val SMALI_ARTIFACT = githubReleaseArtifact(
            id = "smali",
            version = SMALI_VERSION,
            fileName = "smali-$SMALI_VERSION-fat-release.jar",
            repository = "baksmali/smali",
            tag = SMALI_VERSION,
            sha256 = "32fa0e88a6c397b3922201adf5f3e534fbaed5a663c71d0c558c3ddce0af844a",
            sizeBytes = 5_384_623L,
        )
        internal val BAKSMALI_ARTIFACT = githubReleaseArtifact(
            id = "baksmali",
            version = SMALI_VERSION,
            fileName = "baksmali-$SMALI_VERSION-fat-release.jar",
            repository = "baksmali/smali",
            tag = SMALI_VERSION,
            sha256 = "37ae4a41a8886e15c20b8362fa4250f96bbdb55e1a608199ad8b5dff068b588f",
            sizeBytes = 4_447_943L,
        )
        /**
         * 分析档与构建链共用 Termux 的 aapt2 与运行库；平台包也只在这一处钉死，
         * 两处各写一套摘要迟早会漂移成「同一个文件两个哈希」。
         */
        internal val ARTIFACTS = listOf(
            JADX_ARTIFACT,
            APKTOOL_ARTIFACT,
            SMALI_ARTIFACT,
            BAKSMALI_ARTIFACT,
        ) + TermuxPackages.AAPT2_WITH_LIBRARIES + AndroidSdkPackages.PLATFORM_37

        private fun githubReleaseArtifact(
            id: String,
            version: String,
            fileName: String,
            repository: String,
            tag: String,
            sha256: String,
            sizeBytes: Long,
        ): VerifiedArtifact {
            val officialUrl = "https://github.com/$repository/releases/download/$tag/$fileName"
            return VerifiedArtifact(
                id = id,
                version = version,
                fileName = fileName,
                url = officialUrl,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                preferredUrls = GITHUB_PROXY_PREFIXES.map { prefix -> prefix + officialUrl },
            )
        }

        internal val APKTOOL_WRAPPER = """
            #!/bin/sh
            eta_root=/opt/eta/apk-analysis/current
            case "${'$'}{1:-}" in
              b|build)
                shift
                exec java -jar "${'$'}eta_root/lib/apktool.jar" build "${'$'}@" \
                  -p "${'$'}eta_root/framework" --aapt "${'$'}eta_root/bin/aapt2"
                ;;
              d|decode)
                shift
                exec java -jar "${'$'}eta_root/lib/apktool.jar" decode "${'$'}@" -p "${'$'}eta_root/framework"
                ;;
            esac
            exec java -jar "${'$'}eta_root/lib/apktool.jar" "${'$'}@"
        """.trimIndent() + "\n"

        /** Termux aapt2 依赖 bionic 运行库；version 输出里的 linker 告警会干扰 apktool 的版本识别。 */
        internal val AAPT2_WRAPPER = """
            #!/bin/sh
            eta_root=/opt/eta/apk-analysis/current
            LD_LIBRARY_PATH="${'$'}eta_root/lib"
            export LD_LIBRARY_PATH
            if [ "${'$'}{1:-}" = version ]; then
              eta_output=$("${'$'}eta_root/libexec/aapt2" version 2>&1)
              eta_status=${'$'}?
              printf '%s\n' "${'$'}eta_output" | grep -v '^WARNING: linker: '
              exit "${'$'}eta_status"
            fi
            exec "${'$'}eta_root/libexec/aapt2" "${'$'}@"
        """.trimIndent() + "\n"

        internal val JAVA_WRAPPER = """
            #!/bin/sh
            exec /usr/bin/java "${'$'}@"
        """.trimIndent() + "\n"

        private fun javaJarWrapper(fileName: String): String =
            "#!/bin/sh\nexec java -jar /opt/eta/apk-analysis/current/lib/$fileName \"${'$'}@\"\n"
    }
}
